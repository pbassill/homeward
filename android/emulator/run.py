#!/usr/bin/env python3
"""Runs Homeward on an emulator, first as a parent's phone and then as a child's, and checks what it does.

    run.py --relay homeward-relay --app app-debug.apk --tests app-debug-androidTest.apk --keep some/directory

It needs one emulator of its own, with a plain AOSP image (it uses "su"), and "adb" on the path. NEVER point it at a
phone that anybody uses: it removes Homeward with everything in it, makes it Device Owner, and sets and clears the PIN.

The steps inside the app are the tests marked @OrderedStep in app/src/androidTest. Android lets an app under test do
things from the background that it would refuse otherwise. So whatever has to work by itself, such as an SOS with the
display off, is started here as a person would start it, with no test running, and watched from outside.

It never opens the dialler and never places a call.
"""

import argparse
import json
import os
import pathlib
import re
import secrets
import shlex
import socketserver
import subprocess
import sys
import threading
import time
import urllib.request
import xml.etree.ElementTree as ElementTree

APP = "io.github.pbassill.homeward"
TESTS = APP + ".test"
STEP = APP + ".device."
PIN = "1234"
GREETING = "homeward-probe"
COMPUTER = "10.0.2.2"  # what the emulator calls the computer it runs on
SEGMENT_MILLIS = 10_000
SOS_TYPES = 0x08 | 0x40 | 0x80  # location, camera, microphone
ASKED_FOR = "ACCESS_FINE_LOCATION|ACCESS_BACKGROUND_LOCATION|CAMERA|RECORD_AUDIO|POST_NOTIFICATIONS|SEND_SMS"
OUR_TUNNEL = "198.18.53.1"
MUTED_AS_GROUP, MUTED_AS_SILENT = 1 << 10, 1 << 11  # MUTE_REASON_* in Android's NotificationAttentionHelper

# These are the words on the screen: res/values/strings_child.xml and strings_parent.xml.
CHILD_SOS = "SOS: I need help"
HOLD_HERE = "SOS button. Press and hold it to tell your parents you need help."
ACKNOWLEDGE = "I have seen this. Stop the siren"


class Stop(Exception):
    """The rest of this part would mean nothing."""


class Report:
    def __init__(self, keep):
        self.keep = keep
        self.rows = []
        self.failed = 0

    def check(self, what, ok, detail=""):
        """Goes on after a failure, so that one run says as much as it can."""
        self._add("pass" if ok else "FAIL", what, "" if ok else detail)
        if not ok:
            self.failed += 1
            self._picture()
        return ok

    def need(self, what, ok, detail=""):
        if not self.check(what, ok, detail):
            raise Stop(what)
        return ok

    def seen(self, what, result):
        """For what Android does not promise. It is written down, and neither answer is a failure."""
        self._add("seen", what, result)

    def broke(self, part, error):
        self.failed += 1
        self._add("FAIL", f"{part} stopped early", str(error))
        self._picture()

    def record(self, name, *commands):
        """Keeps what Android says about itself, for a failure that the log does not explain."""
        with open(self.keep / f"{name}.txt", "w", encoding="utf-8") as out:
            for command in commands:
                try:
                    text = shell(command)
                except (OSError, subprocess.SubprocessError) as e:
                    text = str(e)
                out.write(f"$ {command}\n{text}\n\n")

    def part(self, name):
        self._add("", name, "")

    def _add(self, result, what, detail):
        self.rows.append((result, what, str(detail)))
        print(f"{result:5} {what}" + (f": {detail}" if detail else ""), flush=True)

    def _picture(self):
        try:
            png = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30).stdout
            (self.keep / f"failure-{self.failed:02}.png").write_bytes(png)
        except (OSError, subprocess.SubprocessError) as e:
            print(f"      no screenshot: {e}", flush=True)

    def write_summary(self):
        path = os.environ.get("GITHUB_STEP_SUMMARY")
        if not path:
            return
        lines = ["## Homeward on an emulator", "", "| Result | What |", "| - | - |"]
        for result, what, detail in self.rows:
            text = f"**{what}**" if not result else what + (f": {detail}" if detail else "")
            lines.append(f"| {result} | {text[:400].replace('|', '/').replace(chr(10), ' ')} |")
        with open(path, "a", encoding="utf-8") as out:
            out.write("\n".join(lines) + "\n")


# Talking to the emulator


def adb(*arguments, timeout=60, strict=True):
    done = subprocess.run(
        ["adb", *arguments], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout,
    )
    text = done.stdout.decode("utf-8", "replace")
    if strict and done.returncode != 0:
        raise Stop(f"adb {arguments[0]} failed: {text.strip()[-500:]}")
    return text


def shell(command, timeout=60, strict=False):
    return adb("shell", command, timeout=timeout, strict=strict)


def until(seconds, probe):
    """Asks again and again, and returns the first answer that is not empty, or the last one."""
    deadline = time.monotonic() + seconds
    while True:
        try:
            answer = probe()
        except (subprocess.TimeoutExpired, OSError):
            answer = None
        if answer or time.monotonic() > deadline:
            return answer
        time.sleep(1)


def pid():
    found = shell(f"pidof {APP}").split()
    return found[0] if found and found[0].isdigit() else None


def device_millis():
    """By the emulator's clock, which is the one that the app uses."""
    return int(shell("date +%s", strict=True)) * 1000


def is_dark():
    state = re.search(r"mWakefulness=(\w+)", shell("dumpsys power"))
    return state is not None and state[1] in ("Asleep", "Dozing")


def open_app():
    """As a person would: the app must have been on the screen before it can keep itself running."""
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
    shell(f"am start -n {APP}/.ui.MainActivity", strict=True)
    if not until(60, lambda: service("link.LinkService")):
        raise Stop("Homeward does not keep itself running")


def kill_app():
    """As if it had crashed, or Android had needed the memory. Android is not told why."""
    before = pid()
    if before is None:
        raise Stop("Homeward was not running")
    shell(f"su 0 kill -9 {before}", strict=True)
    return before


def service(name):
    """What Android says about one of our services, if it is running."""
    text = shell(f"dumpsys activity services {APP}/.{name}")
    return text if "app=ProcessRecord" in text else ""


def is_using(operation):
    """Whether the app has the camera or the microphone open at this moment."""
    return "(running)" in shell(f"appops get {APP} {operation}")


def places_on_screen():
    shell("uiautomator dump /data/local/tmp/window.xml")
    return nodes(shell("cat /data/local/tmp/window.xml"))


def nodes(xml):
    """Every text and description in a window, with the middle of where it is."""
    try:
        tree = ElementTree.fromstring(xml.strip())
    except ElementTree.ParseError:
        return {}
    found = {}
    for node in tree.iter("node"):
        corners = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", node.get("bounds", ""))
        if not corners:
            continue
        left, top, right, bottom = map(int, corners.groups())
        for label in (node.get("text"), node.get("content-desc")):
            if label:
                found[label] = ((left + right) // 2, (top + bottom) // 2)
    return found


def find(label):
    return until(60, lambda: places_on_screen().get(label))


def wait_for_boot(after=None):
    """Waits for a start that is not the one called [after]. Returns its name."""
    def started():
        name = shell("cat /proc/sys/kernel/random/boot_id").strip()
        ready = shell("getprop sys.boot_completed").strip() == "1" and "package:" in shell("pm path android")
        return name if ready and re.fullmatch(r"[0-9a-f-]{36}", name) and name != after else None

    name = until(600, started)
    if not name:
        raise Stop("the emulator did not start in ten minutes")
    return name


# Who can reach the computer


class Probe(socketserver.ThreadingTCPServer):
    daemon_threads = True

    class Greet(socketserver.BaseRequestHandler):
        def handle(self):
            self.request.sendall((GREETING + "\n").encode())


class Reach:
    """Tries to connect to the computer as different apps. The address is not the phone's own, so the VPN rules apply."""

    def __init__(self, port):
        self.port = port

    def outsider(self):
        return self.ask("connect", f"{COMPUTER}:{self.port}")

    def outsider_can(self):
        return self.outsider() == "reached:" + GREETING

    def shell_can(self):
        return GREETING in shell(f"sleep 2 | nc -w 4 {COMPUTER} {self.port}")

    def homeward_can(self):
        """The same program, but under Homeward's own user id, which is what the rules go by."""
        return GREETING in shell(f"run-as {APP} sh -c 'sleep 2 | nc -w 4 {COMPUTER} {self.port}'")

    @staticmethod
    def ask(method, argument):
        uri = f"content://{TESTS}.outsider"
        # The "content" program does not take an empty argument.
        given = f" --arg {shlex.quote(argument)}" if argument else ""
        text = shell(f"content call --uri {uri} --method {method}{given}")
        outcome = re.search(r"outcome=([^},\]\s]+)", text)
        return outcome[1] if outcome else f"no answer: {text.strip()[-300:]}"

    def all_refused(self, times=3):
        """Only a refusal counts. "No answer" means that the other app did not get as far as trying."""
        return all(self.outsider().startswith("refused:") for _ in range(times))


# The relay


class Relay:
    def __init__(self, program, data):
        self.setup_token = secrets.token_urlsafe(32)
        self.process = subprocess.Popen(
            [program, "-listen", "127.0.0.1:0", "-data", str(data)],
            env={**os.environ, "HOMEWARD_SETUP_TOKEN": self.setup_token},
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8",
        )
        self.port = self._port()
        self.url = f"http://127.0.0.1:{self.port}"
        # It must go on reading, or the relay would wait for room to write.
        threading.Thread(target=self._drain, daemon=True).start()

    def _port(self):
        for line in self.process.stdout:
            address = re.search(r'"addr":"127\.0\.0\.1:(\d+)"', line)
            if address:
                return int(address[1])
        raise Stop("the relay did not start")

    def _drain(self):
        for _ in self.process.stdout:
            pass

    def call(self, method, path, token, body=None):
        request = urllib.request.Request(self.url + "/v1" + path, method=method, data=body)
        request.add_header("Authorization", "Bearer " + token)
        if body is not None:
            request.add_header("Content-Type", "application/json")
        with urllib.request.urlopen(request, timeout=20) as answer:
            return json.load(answer)

    def post(self, token, envelope):
        self.call("POST", "/envelopes", token, envelope.encode())

    def every(self, path, token):
        items, after = [], 0
        while True:
            page = self.call("GET", f"{path}?after={after}", token)
            if not page["items"]:
                return items
            items += page["items"]
            after = page["next"]


class Recordings:
    """The recordings of one SOS, as the relay lists them: which track, which number, and when each began."""

    def __init__(self, relay, token, sos_id):
        self.relay, self.token, self.sos_id = relay, token, sos_id

    def since(self, when):
        items = [i for i in self.relay.every(f"/media/{self.sos_id}", self.token) if i["startedAt"] >= when]
        return {track: sum(i["track"] == track for i in items) for track in ("audio", "av")}

    def reach(self, when, number, seconds, also=lambda: True):
        """Waits for [number] of each track that began after [when]. Calls [also] each time it looks."""
        seen = {}

        def enough():
            nonlocal seen
            also()
            seen = self.since(when)
            return all(count >= number for count in seen.values())

        return bool(until(seconds, enough)), seen


# The tests inside the app


def run_tests(report, what, *arguments, **values):
    given = [*arguments, *(part for name, value in values.items() for part in ("-e", name, str(value)))]
    command = f"am instrument -w -r {shlex.join(given)} {TESTS}/androidx.test.runner.AndroidJUnitRunner"
    out = shell(command, timeout=900)
    finished = [code for code in re.findall(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", out) if code != "1"]
    # 0 is a pass. A test that was left out is not one.
    ok = bool(finished) and all(code == "0" for code in finished)
    if not ok:
        print(out[-6000:], flush=True)
    return report.check(f"{what} ({len(finished)} tests)", ok, "see the output of the tests")


def step(report, name, what, **values):
    return run_tests(report, what, "-e", "class", STEP + name, **values)


def need_step(report, name, what, **values):
    if not step(report, name, what, **values):
        raise Stop(what)


def handover(name):
    return shell(f"run-as {APP} cat files/emulator/{name}", strict=True).strip()


def connect_relay(relay):
    """The app may only use http to the phone itself, so adb carries that on to the computer."""
    adb("reverse", f"tcp:{relay.port}", f"tcp:{relay.port}")


# The two stories


def install(report, options):
    for package in (TESTS, APP):
        adb("uninstall", package, strict=False)
    for apk in (options.app, options.tests):
        result = adb("install", "-t", apk, timeout=300, strict=False)
        report.need(f"{pathlib.Path(apk).name} installs", "Success" in result, result.strip())


def as_a_parent(report, options, relay):
    report.part("A phone in no family")
    install(report, options)
    connect_relay(relay)
    run_tests(report, "Keystore and dialler", "-e", "package", APP + ".device", "-e", "notAnnotation", STEP + "OrderedStep")
    # The tests above deleted the keys.
    shell(f"pm clear {APP}", strict=True)

    report.part("A parent's phone")
    need_step(
        report, "ParentSetUp", "It starts a family, and a child's phone joins",
        relay=relay.url, setupToken=relay.setup_token,
    )
    # The parent presses Allow. Everything else is as Android sets it.
    shell(f"pm grant {APP} android.permission.POST_NOTIFICATIONS", strict=True)
    shell(f"locksettings set-pin {PIN}", strict=True)
    try:
        open_app()
        shell("input keyevent KEYCODE_HOME")
        shell("input keyevent KEYCODE_SLEEP")
        report.need("The display is off and the phone is locked", until(30, is_dark))
        # For ten seconds after it was on the screen, an app may open another by itself. This one must be Android's doing.
        time.sleep(12)
        relay.post(handover("token"), handover("sos-start-1.json"))
        wake_and_answer(report)
        answer_in_do_not_disturb(report, relay)
    finally:
        shell("cmd notification set_dnd off")
        shell(f"locksettings clear --old {PIN}")


def siren_sounds():
    uid = re.search(rf"package:{re.escape(APP)} uid:(\d+)", shell(f"pm list packages -U {APP}"))
    ours = uid and f"u/pid:{uid[1]}/"
    wanted = ("AudioTrack", "state:started", "USAGE_ALARM")
    return bool(ours) and any(ours in line and all(w in line for w in wanted) for line in shell("dumpsys audio").splitlines())


def alert_is_up():
    """A screen can be the topmost one in the dark too."""
    return not is_dark() and re.search(r"ResumedActivity.*AlertActivity", shell("dumpsys activity activities"))


def opened_by_android():
    """How often Android has opened Homeward's screen because a notification asked for it."""
    return shell("logcat -b events -d -v raw -s sysui_fullscreen_notification").count(f"|{APP}|")


def sounding_alert():
    """Android has one sound for all notifications. This is the key of its owner, if that is an alert of Homeward."""
    found = re.search(rf"mSoundNotificationKey=(\S*\|{re.escape(APP)}\|300\|\S*)", shell("dumpsys notification"))
    return found and found[1]


def answer(report):
    button = find(ACKNOWLEDGE)
    if report.check("The alert can be answered without the PIN", button, "there is no such button"):
        shell(f"input tap {button[0]} {button[1]}")
        report.check("Answering stops the siren", until(20, lambda: not siren_sounds()))


def answer_in_do_not_disturb(report, relay):
    report.part("A parent's phone: an alert in Do Not Disturb")
    shell("cmd notification set_dnd priority")
    shell("input keyevent KEYCODE_SLEEP")
    report.need("The display is off again", until(30, is_dark))
    before = sounding_alert()  # a sound that has run out still has its owner
    relay.post(handover("token"), handover("sos-start-2.json"))
    # Homeward cannot tell whether its siren is let through, so the notification has to sound as well.
    ours = until(60, lambda: sounding_alert() not in (None, before) and sounding_alert())
    report.check("The notification sounds by itself too", ours, ours)
    report.check("The alert covers the lock screen", until(75, alert_is_up))
    answer(report)
    if ours:
        report.check("Answering stops the sound of the notification", until(20, lambda: sounding_alert() != ours))


def wake_and_answer(report):
    report.check("The siren sounds, on the alarm channel", until(60, siren_sounds))
    # Android's own interface may be starting again just now. Homeward asks for the screen every 20 to 25 seconds.
    if not report.check("The alert covers the lock screen", until(75, alert_is_up)):
        interface = "dumpsys activity service com.android.systemui/.SystemUIService"
        report.record(
            "why-no-alert",
            # Its own list of what it can be asked, and then why it did or did not open the screen.
            f"{interface} --list",
            f"{interface} NotifInterruptLog",
            f"{interface} NotifHeadsUpLog",
            f"{interface} NotifLog",
            f"{interface} VisualInterruptionDecisionProviderImpl",
            f"{interface} NotificationInterruptStateProviderImpl",
            f"appops get {APP}",
            "dumpsys notification --noredact",
            "dumpsys power",
            "dumpsys window policy",
        )
    before = opened_by_android()
    report.check("Android opened it, because the notification asked", before, before)
    shell("input keyevent KEYCODE_SLEEP")
    if report.check("The display can be turned off", until(10, is_dark)):
        # Nobody has answered yet.
        report.check("It comes on again by itself", until(75, lambda: not is_dark()))
        report.check("With the alert over the lock screen", until(10, alert_is_up))
        report.check("Android opened that too", opened_by_android() > before)
    answer(report)


def as_a_child(report, options, relay, reach):
    report.part("A child's phone: set-up")
    install(report, options)
    connect_relay(relay)
    report.need("Without Homeward, another app reaches the computer", until(60, reach.outsider_can), reach.outsider())
    asked = re.findall(rf"android\.permission\.({ASKED_FOR}): granted=(\w+)", shell(f"dumpsys package {APP}"))
    report.check("Nobody has given Homeward a permission yet", asked and all(given == "false" for _, given in asked), asked)
    owner = shell(f"dpm set-device-owner {APP}/.guard.AdminReceiver")
    report.need("Homeward becomes Device Owner", "Success" in owner, owner.strip())
    shell(f"dumpsys deviceidle whitelist +{APP}", strict=True)  # as in docs/SETUP.md
    adb("emu", "geo", "fix", "-0.1276", "51.5072")  # the middle of London
    need_step(
        report, "ChildSetUp", "It joins a family, gives itself the permissions and sets the restrictions",
        relay=relay.url, setupToken=relay.setup_token,
    )
    token = handover("token")
    open_app()
    what_is_refused(report, options, reach)
    internet_on(report, reach)
    messages(report, relay, token)
    relay.post(token, handover("internet-off.json"))
    internet_off(report, reach)
    recordings = sos_in_the_dark(report, relay, token)
    end_sos(report, relay, recordings)
    report.part("A child's phone: the internet comes back, and Homeward goes")
    relay.post(handover("token"), handover("internet-on.json"))
    report.check("When parents turn it on, another app connects again", until(60, reach.outsider_can), reach.outsider())
    release(report, options, reach)


def what_is_refused(report, options, reach):
    answer = reach.ask("startSosService", "")
    report.check("Another app cannot start an SOS", answer == "refused:SecurityException", answer)
    report.check("No SOS is running", not service("sos.SosService"))
    again = adb("install", "-r", "-t", options.tests, timeout=300, strict=False)
    report.check("Installing an app is refused", "Success" not in again)
    report.check("Removing Homeward is refused", "Success" not in adb("uninstall", APP, strict=False))
    before = pid()
    shell(f"am force-stop {APP}")
    report.check("Stopping Homeward by force is refused", before is not None and pid() == before)


def tunnel_is_up():
    return OUR_TUNNEL in shell("su 0 ip -o addr show")


def internet_on(report, reach):
    report.part("A child's phone: internet on")
    report.check("The tunnel is up", until(60, tunnel_is_up))
    report.check("Another app connects", until(30, reach.outsider_can), reach.outsider())
    report.check("So do the shell and Homeward", reach.shell_can() and reach.homeward_can())
    found = until(60, lambda: reach.ask("lookup", "example.com").startswith("found:"))
    report.check("An ordinary name is found", found, "this needs the internet, and the family resolver")
    other = reach.ask("lookup", "one.one.one.one")
    report.check("The name of another resolver is not", other.startswith("refused:"), other)


def alerts(channel):
    """What Android decided about the sound of each notification on this channel: {its tag: why it was muted}."""
    events = shell("logcat -b events -d -v raw -s notification_enqueue notification_alert")
    ours = re.escape(APP)
    tags = re.findall(rf",{ours},\d+,([^,]+),\d+,Notification\(channel={channel} ", events)
    # The first time counts. The numbers are: vibrates, sounds, blinks, politeness, why not.
    why = dict(reversed(re.findall(rf"\|{ours}\|\d+\|([^|,]+)\|\d+,\d+,\d+,\d+,-?\d+,(\d+)\]", events)))
    return {tag: int(why[tag]) for tag in tags if tag in why}


def messages(report, relay, token):
    """Android 16 silences the second of two notifications that an app leaves loose."""
    report.part("A child's phone: messages")
    for number in (1, 2):
        relay.post(token, handover(f"message-{number}.json"))
        report.check(f"Message {number} is shown", until(30, lambda: len(alerts("child-messages")) == number))
    muted = list(alerts("child-messages").values())
    loud = [not why & (MUTED_AS_GROUP | MUTED_AS_SILENT) for why in muted]
    report.check("Android silenced neither for being one of several", len(loud) == 2 and all(loud), muted)


def internet_off(report, reach):
    report.part("A child's phone: internet off")
    report.need("Another app is cut off", until(90, reach.all_refused), reach.outsider())
    report.check("So is the shell", not reach.shell_can())
    report.check("Homeward is not", until(20, reach.homeward_can))
    before = kill_app()
    report.check("Right after Homeward is killed, another app is still cut off", reach.all_refused(), reach.outsider())
    report.check("It starts again by itself", until(120, lambda: pid() not in (None, before)))
    back = until(120, lambda: service("guard.vpn.HomewardVpnService") and tunnel_is_up())
    report.check("So does its tunnel", back)
    report.check("Another app is still cut off", reach.all_refused(), reach.outsider())
    report.check("Homeward still is not", until(20, reach.homeward_can))


def sos_in_the_dark(report, relay, token):
    report.part("A child's phone: an SOS")
    open_app()
    button = report.need("The SOS button is on the first screen", find(CHILD_SOS))
    shell(f"input tap {button[0]} {button[1]}")
    button = report.need("Pressing it opens the SOS screen", find(HOLD_HERE))
    report.check("Opening it starts nothing", not service("sos.SosService"))
    shell(f"input swipe {button[0]} {button[1]} {button[0]} {button[1]} 2500")
    report.need("Holding the button starts the SOS", until(20, lambda: service("sos.SosService")))
    report.need("The display goes dark", until(20, is_dark))
    dark_from = device_millis() + 1000

    state = service("sos.SosService")
    types = re.search(r"types=(?:0x)?([0-9A-Fa-f]+)", state)
    allowed = types is not None and int(types[1], 16) & SOS_TYPES == SOS_TYPES
    report.check("Android allows the camera, the microphone and location", allowed, types and types[0])
    report.check("The camera is on", until(60, lambda: is_using("CAMERA")))
    report.check("The microphone is on", until(60, lambda: is_using("RECORD_AUDIO")))

    listed = until(120, lambda: relay.every("/media", token))
    report.need("A recording reaches the relay", listed)
    recordings = Recordings(relay, token, listed[0]["sosId"])
    lit = []
    ok, seen = recordings.reach(dark_from, 3, 240, also=lambda: is_dark() or lit.append(1))
    report.check("Sound and video keep arriving", ok, seen)
    report.check("The display stays dark all the while", not lit, f"it was on {len(lit)} times")
    dark_to = device_millis()

    report.part("A child's phone: an SOS after Homeward is killed")
    before = kill_app()
    killed_at = device_millis()
    ok, seen = recordings.reach(killed_at + 1000, 2, 240)
    report.check("It starts again by itself, and so do sound and video", ok and pid() != before, seen)
    report.check("The display is still dark", is_dark())

    after_a_restart(report, relay, recordings)

    step(
        report, "ChildEvidence", "Every recording opens for a parent, and plays to its end",
        sosId=recordings.sos_id, darkFrom=dark_from, darkTo=dark_to, killedAt=killed_at,
    )
    return recordings


def after_a_restart(report, relay, recordings):
    report.part("A child's phone: restarted during the SOS, with the internet off")
    reach = Reach(report.probe_port)
    shell(f"locksettings set-pin {PIN}", strict=True)
    before = shell("cat /proc/sys/kernel/random/boot_id").strip()
    adb("reboot")
    wait_for_boot(after=before)
    started = device_millis()
    report.logs.start()
    connect_relay(relay)
    locked = "RUNNING_LOCKED" in shell("am get-started-user-state 0")
    report.need("The phone waits for its PIN", locked)
    answers = [reach.outsider() for _ in range(8)]
    leaked = [a for a in answers if a.startswith("reached:")]
    report.check("Before the PIN, another app is cut off", not leaked and answers[-1].startswith("refused:"), answers)
    report.check("Before the PIN, Homeward is running", until(90, pid))
    report.check("Before the PIN, the SOS goes on", until(90, lambda: service("sos.SosService")))
    _, seen = recordings.reach(started, 1, 90)
    report.seen("Before the PIN, recordings that arrive, by track", seen)

    shell(f"locksettings verify --old {PIN}")
    unlocked = until(60, lambda: "RUNNING_UNLOCKED" in shell("am get-started-user-state 0"))
    report.need("The PIN unlocks the phone", unlocked)
    since = device_millis()
    ok, seen = recordings.reach(since, 2, 240)
    report.check("After the PIN, sound and video arrive", ok, seen)
    report.check("Another app is still cut off", reach.all_refused(), reach.outsider())
    shell(f"locksettings clear --old {PIN}", strict=True)


def end_sos(report, relay, recordings):
    report.part("A child's phone: the parents end the SOS")
    recordings.token = handover("token")
    open_app()
    running = until(120, lambda: service("sos.SosService") and is_using("CAMERA") and is_using("RECORD_AUDIO"))
    report.check("It is still recording", running)
    relay.post(recordings.token, handover("sos-end.json"))
    stopped = until(60, lambda: not is_using("CAMERA") and not is_using("RECORD_AUDIO"))
    report.check("The camera and the microphone stop", stopped)
    report.check("The SOS service has gone", until(30, lambda: not service("sos.SosService")))
    ended = device_millis()
    # Long enough for another recording, if there were one.
    more, seen = recordings.reach(ended, 1, 3 * SEGMENT_MILLIS // 1000)
    report.check("Nothing new is recorded", not any(seen.values()), seen)


def release(report, options, reach):
    need_step(report, "ChildRelease", "The recovery code takes Homeward off")
    for name in ("always_on_vpn_app", "always_on_vpn_lockdown"):
        value = shell(f"settings get secure {name}").strip()
        report.check(f"{name} is empty", value in ("null", "", "0"), value)
    report.check("There is no tunnel", until(20, lambda: not tunnel_is_up()))
    report.check("Nobody owns the phone", APP not in shell("dpm list-owners"))
    report.check("Another app connects", until(30, reach.outsider_can), reach.outsider())
    again = adb("install", "-r", "-t", options.tests, timeout=300, strict=False)
    report.check("Installing an app works", "Success" in again, again.strip())
    gone = adb("uninstall", APP, strict=False)
    report.check("Removing Homeward works", "Success" in gone, gone.strip())
    report.check("And then another app still connects", until(30, reach.outsider_can), reach.outsider())


# Putting it together


class Logs:
    """adb stops listening when the emulator restarts, so this is started again then."""

    def __init__(self, path):
        self.path = path
        self.process = None

    def start(self):
        self.stop()
        with open(self.path, "ab") as out:
            self.process = subprocess.Popen(["adb", "logcat", "-b", "main,system,crash,events"], stdout=out, stderr=subprocess.STDOUT)

    def stop(self):
        if self.process:
            self.process.kill()
            self.process.wait()


def main():
    parser = argparse.ArgumentParser(description="Runs Homeward on an emulator. See the top of this file.")
    parser.add_argument("--relay", required=True, help="the homeward-relay program")
    parser.add_argument("--app", required=True, help="the debug APK")
    parser.add_argument("--tests", required=True, help="the androidTest APK")
    parser.add_argument("--keep", required=True, type=pathlib.Path, help="an empty directory for logs, pictures and the relay's data")
    options = parser.parse_args()
    (options.keep / "evidence").mkdir(parents=True, exist_ok=True)
    report = Report(options.keep / "evidence")
    report.logs = Logs(report.keep / "logcat.txt")

    relay = None
    try:
        wait_for_boot()
        if shell("getprop ro.kernel.qemu").strip() != "1" and shell("getprop ro.boot.qemu").strip() != "1":
            print("This is not an emulator. Nothing was done.")
            return 2
        report.logs.start()
        # A slow start makes Android say that its own interface does not respond, and that notice would cover Homeward.
        shell("settings put global hide_error_dialogs 1", strict=True)
        relay = Relay(options.relay, options.keep / "relay-data")
        probe = Probe(("127.0.0.1", 0), Probe.Greet)
        threading.Thread(target=probe.serve_forever, daemon=True).start()
        report.probe_port = probe.server_address[1]
        for name, story in (
            ("The parent's phone", lambda: as_a_parent(report, options, relay)),
            ("The child's phone", lambda: as_a_child(report, options, relay, Reach(report.probe_port))),
        ):
            try:
                story()
            except (Stop, OSError, subprocess.SubprocessError, KeyError, ValueError) as e:
                report.broke(name, e)
    finally:
        report.logs.stop()
        if relay:
            relay.process.terminate()
        report.write_summary()
    passed = sum(row[0] == "pass" for row in report.rows)
    print(f"{passed} passed, {report.failed} failed")
    return 1 if report.failed else 0


if __name__ == "__main__":
    sys.exit(main())

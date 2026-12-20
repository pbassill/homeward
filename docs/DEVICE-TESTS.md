# Tests on a real phone

Most of Homeward's automated tests run on a computer. They show that the app makes the right decisions and gives
Android the right instructions. Some are written for an emulator, which is a pretend phone with plain Android: see
[What an emulator covers](#what-an-emulator-covers). Neither can show what a real phone then does. This page lists
what is still **unproven**, as steps a parent can follow.

Nobody has run these tests yet. Until you have, treat each item as "should work", not "works".

Sections 1 to 8 cover the controls on the child's phone: set-up, internet times, websites, app installs and
removing Homeward. Section 5 checks only that those controls do not get in the way of an SOS, a call or a text.
Sections 9 to 11 cover the SOS itself, location, and what parents' phones do.

## Before you start

- **Never call 999 as a test, and never ask a child to.** Where a test needs a call, ring the other parent.
- Use the child's phone before you hand it over. Allow about two hours, and an overnight wait for test 3.6.
- Have ready: both parents' phones, home Wi-Fi, a SIM with mobile data in the child's phone, the recovery
  code on paper, and the computer you used for set-up.
- Do sections 9 to 11 as well before anyone relies on Homeward. Use an SOS **drill** unless a test says otherwise,
  and tell the other parent first.
- Do sections 1 to 6 **before** the Lock down step. Lock down turns USB debugging off.
- Write down for each test: pass, fail, or could not test, with the date, the phone model, and the
  GrapheneOS and Vanadium versions. Do the tests marked **(repeat)** again after a GrapheneOS update.
- If a test fails, look at **For parents** on the child's phone first. A problem listed there means Homeward
  knows. A failure that is *not* listed there matters more: please report it, without names, places or numbers.

Any site that is on your list will do where a test says "an allowed site". `example.com` stands for a
site that is not on it.

## 1. Set-up and permissions

| # | Do this | You should see |
| - | - | - |
| 1.1 | On the child's phone open Homeward, then **For parents**. Press **Check again**. | No mention of "does not control this phone". Any problems left are steps you have not done yet. |
| 1.2 | Open Settings, Apps, Homeward, Permissions. | Location "all the time", Camera, Microphone, Notifications and SMS are allowed. They cannot be changed. |
| 1.3 | On the same page look at **Network**. | Allowed. Write down whether you can switch it off. If you can, a child could cut Homeward off: tell the child why not to, and report it. |
| 1.4 | Pull down Quick Settings. Try to turn off location, and to block the camera and the microphone. | Each is missing or refuses. |
| 1.5 | Try aeroplane mode, changing the date and time, adding a user, hotspot, and Settings, Network, Private DNS. | Each refuses, with a message that the phone is managed. |
| 1.6 | Try to uninstall Homeward, and to force stop it in Settings, Apps. | Both refuse. |
| 1.7 | Hold the power button and try to restart in safe mode. | Not offered, or the phone starts normally. |
| 1.8 | Restart the phone, unlock it, wait two minutes, then repeat 1.1 and 1.2. | The same as before. |
| 1.9 | Look at the lock screen and at Settings. | The lock screen says that Homeward manages the phone. Homeward is not hidden. |
| 1.10 | Open Settings, Apps, Homeward, Notifications, and switch off the notification that says Homeward is running, if it can be. Open **For parents** and press **Check again**. | For parents, and the parents' phones, say that the notice is hidden. Switch it on again. |

## 2. Internet on: the filter

Do this section on home Wi-Fi, then again with Wi-Fi off and only mobile data. Many mobile networks use
only IPv6, which works differently. **(repeat)**

| # | Do this | You should see |
| - | - | - |
| 2.1 | With the internet on, look at the status bar and at the Homeward notification. | A key symbol, and "The internet is on". |
| 2.2 | Use an app that needs the internet, such as weather or maps. | It works at its normal speed. |
| 2.3 | A parent should do this one alone. On a parent's phone, add a well-known adult site to the allowed sites, and open it on the child's phone. Then remove it from the list again. | It does not load, because the family resolver refuses to look it up. This is the only test here that shows the filter working apart from the browser's own list. |
| 2.4 | In the same way, add `one.one.one.one`, open `https://one.one.one.one`, and remove it again. | It does not load. Homeward refuses to look up other resolvers. |
| 2.5 | Join a Wi-Fi network with a sign-in page, such as in a café. | The sign-in page appears and you can get online. If it does not, write down which network. Mobile data should still work. |
| 2.6 | Turn Wi-Fi off and on, and walk out of range and back. | Apps reconnect within about a minute. |
| 2.7 | Leave the phone unused and off the charger for a night, then open an allowed site at once. | It loads. Compare the battery used by Homeward in Settings, Battery, and write it down. |

## 3. Internet off: the block

Do 3.1 to 3.4 on Wi-Fi, then on mobile data only. **(repeat)**

| # | Do this | You should see |
| - | - | - |
| 3.1 | Start a long video on the child's phone in any app that can play one. On a parent's phone choose **Off until...** ten minutes from now. | The video stops when what it had already loaded runs out. Nothing new loads. |
| 3.2 | Open several apps and an allowed site. | None can reach the internet. Pages fail quickly rather than hang. |
| 3.3 | Look at **For parents**. | Internet "Off", and the time it comes back. |
| 3.4 | Wait until the time. Do not touch the phone. | The internet returns by itself within a minute or so. |
| 3.5 | Turn the internet off for an hour. Restart the phone. **Before** you enter the PIN, look for incoming notifications from other apps. Then unlock it and try an allowed site. | Nothing comes through at any point. The internet is still off. |
| 3.6 | Set a schedule for tonight, from bedtime to the morning. Leave the phone locked and off the charger. | Off and on at the right times, even though the phone was asleep. Check on the parent's phone. |
| 3.7 | With USB debugging still on, turn the internet off, then run `adb shell am crash io.github.pbassill.homeward`. Try an allowed site at once, and again after a minute. | Blocked both times. The Homeward notification comes back. |
| 3.8 | With the internet **on**, run the same command and try an allowed site for two minutes. | The internet works or returns within two minutes, and **For parents** then shows "On", not "On, and not filtered". Write down how long the gap was. |
| 3.9 | Turn the internet on again from a parent's phone before the time is up. | It comes back within a minute. |
| 3.10 | With a schedule set, travel to another time zone, or wait for the clocks to change. | Bedtime still follows the time zone chosen on the parent's phone. The parent's phone gives the time in both zones. |
| 3.11 | Turn the internet off. Run `adb shell settings get secure always_on_vpn_lockdown_whitelist`. | It prints `app.grapheneos.networklocation` and nothing else. If it prints nothing, GrapheneOS names that part differently: report it, and look at 10.6 with care. |

Known limit: with the internet **on**, between a restart and the first unlock, and for a moment after a
crash, DNS is not filtered. The website list in the browser does not depend on this.

## 4. Websites

Homeward gives its list to the Vanadium browser. GrapheneOS does not promise that Vanadium obeys it. Do this
after set-up, and **after every Vanadium update**. **(repeat)**

| # | Do this | You should see |
| - | - | - |
| 4.1 | Close Vanadium completely. Open it, type `chrome://policy` and press enter. | `URLBlocklist` contains `*`. `URLAllowlist` is your list. `IncognitoModeAvailability` is 1. `DnsOverHttpsMode` is off. Each has the status OK. Write down any that say "Unknown policy". |
| 4.2 | Open `https://example.com`. | Blocked, with a message that your organisation does not allow it. |
| 4.3 | Open three sites from your list, and follow links inside them. | They work. Pictures and video may be missing if they come from another site: add that site if you want them. |
| 4.4 | From an allowed search page, press a result that is not on your list. | Blocked. |
| 4.5 | Type `http://example.com`, `https://1.1.1.1` and `view-source:https://example.com`. | All blocked. |
| 4.6 | Look for **New incognito tab** in the browser menu. | Missing or greyed out. If it is there, close Vanadium completely and look again. |
| 4.7 | With the browser open, remove a site from the list on a parent's phone. Open that site in a new tab. | Blocked within a minute or so, without a restart. |
| 4.8 | Search for something on an allowed search engine, and open YouTube if it is allowed. | SafeSearch is on and cannot be turned off. YouTube shows Restricted Mode. |
| 4.9 | Open an app that shows web pages inside itself. Follow a link to a site that is not on your list. | Blocked in many apps, but not in all. Apps can ignore this setting. Write down which do. |
| 4.10 | Add a site to a blocked list inside an allowed one, such as a forum on an allowed site. | The forum is blocked and the rest works. |
| 4.11 | Turn on **strict DNS** on a parent's phone. Open an allowed site, then an app that needs the internet. | Only names on your list work, in every app. Many apps stop working. Turn it off again unless you need it. |

| 4.12 | With an install window open, install another browser. Press **Check again** in For parents. Try to open it. | It is greyed out, or a message says that it is switched off. Both parents' phones name the problem. Uninstall it. |
| 4.13 | After Vanadium has updated, look at **For parents**. | It asks for the browser check again, and so do the parents' phones. |

If 4.1 or 4.2 fails, do not confirm the browser check in Homeward. Turn on strict DNS instead.

## 5. Calls, texts and SOS are never in the way

Do this section with the internet **on**, then **off**. The tests with it off are the most important on this page.
**(repeat)**

| # | Do this | You should see |
| - | - | - |
| 5.1 | Ring the child's phone from a parent's phone, and the other way round. | Both work. |
| 5.2 | Send ordinary text messages both ways. | Both arrive. |
| 5.3 | If your SIM offers Wi-Fi calling, switch it on, turn mobile signal off if you can, and repeat 5.1. | Write down the result with the internet on and off. If calls fail only when it is off, switch Wi-Fi calling off on this phone, and report it. |
| 5.4 | Send a Homeward message from a parent's phone. | It arrives, also with the internet off. |
| 5.5 | Start an SOS **drill** on the child's phone. | Both parents' phones sound within seconds, marked as a drill, and the location and recordings arrive, also with the internet off. |
| 5.6 | Turn the internet off. Run `adb shell am crash io.github.pbassill.homeward`, then start a drill at once. | The drill still gets out. This proves that Android lets Homeward through its own block while the filter is not running. |
| 5.7 | Turn the internet off and restart the phone. Start a drill **before** entering the PIN, then another after. | Both get out. Write down how long the first took. |
| 5.8 | Turn the internet off on a parent's phone, then on again, while a drill is running. | The drill carries on. |

If 5.5 or 5.6 fails with the internet off, remove every schedule, do not rely on this phone for SOS, and report it.

## 6. Installing and updating apps

| # | Do this | You should see |
| - | - | - |
| 6.1 | With no install window open, try to install an app from the GrapheneOS App Store, and to open an APK file. | Both refuse. |
| 6.2 | On a parent's phone open an install window for 15 minutes. Install an app from the App Store. | It installs. **For parents** shows until when. |
| 6.3 | While the window is open, update Vanadium and the other apps in the App Store. | They update. Then repeat 4.1 and 4.2. |
| 6.4 | Wait until the window closes by itself. Try to install again. | Refused. |
| 6.5 | Leave the phone for a week without a window. Look in the App Store. | Write down whether Vanadium and the WebView could update. They are expected **not** to, so open a window about once a week. |
| 6.6 | Wait for, or check for, a GrapheneOS system update. | It installs without a window. Afterwards repeat 1.1, 2.1, 3.1, 4.1 and 5.5. |
| 6.7 | Open the app you installed in 6.2 and follow a link to a page inside it. | As in 4.9. |
| 6.8 | Update Homeward itself from the computer, with an install window open. | It updates, and every setting is still there. Write down whether it also works with no window open. |

## 7. The recovery code and removing Homeward

Do 7.1 to 7.4 on each child's phone. Do the rest on **one** phone, before it is in use, because it ends with
setting that phone up again.

| # | Do this | You should see |
| - | - | - |
| 7.1 | Make the recovery code, write it down, and type it back. Try to take a screenshot while it is shown. | The code is accepted. The screenshot is refused or black. |
| 7.2 | Under **Take Homeward off**, type a wrong code three times. | Each time you must wait longer: 5, 10, then 20 seconds. |
| 7.3 | Type one more wrong code, then restart the phone at once and type the **right** code. | It still makes you wait. |
| 7.4 | Choose **Lock down**. Connect the computer and run `adb devices`. Look for Developer options. | The computer does not see the phone. Developer options cannot be switched on. |
| 7.5 | Under **Lock down**, type the recovery code to allow USB debugging again, with no install window open. Install the same Homeward again with `adb install -r`. Wait half an hour and try once more. | Developer options can be switched on. The first install works, and the second is refused. Do the Lock down step again. |
| 7.6 | Turn the internet off from a parent's phone. Then take the SIM out, turn Wi-Fi off, and take Homeward off with the code. | It works with no connection, and says that all restrictions have been lifted. |
| 7.7 | Turn Wi-Fi on. Open `https://example.com` in Vanadium. | It loads. |
| 7.8 | Open Settings, Network and internet, VPN. | Homeward is not always-on and "Block connections without VPN" is off. If either is still on, switch it off, and report it. |
| 7.9 | Go through 1.2 to 1.6 again. | Nothing refuses any more. The line on the lock screen has gone. |
| 7.10 | Before you leave the family, look at the child's place on a parent's phone, walk for twenty minutes, and look again. Then start a drill. | The place stays where it was. The drill still sends where the phone is. |
| 7.11 | Choose **Leave the family**, then uninstall Homeward. Restart the phone. | It uninstalls. The internet, calls and texts still work. |
| 7.12 | Set the phone up again from the beginning, as in the set-up guide. | It works as it did the first time. |

### If the recovery code is lost

| # | Do this | You should see |
| - | - | - |
| 7.13 | Only on a phone with nothing on it that you need. Turn it off. Hold power and volume down, choose Recovery mode, then Wipe data. | **This erases the phone.** Write down whether it works. It is expected to, because the restriction covers only the button in Settings. If it does not, the paper with the code is the only way out, so keep two copies. |

## 8. Settings by hand

| # | Do this | You should see |
| - | - | - |
| 8.1 | Go through **Settings to make by hand** in Homeward. | Each setting is where the text says. Names move between GrapheneOS versions: report any that you cannot find. |
| 8.2 | Remove the screen lock for a moment and open that page. | It warns that there is no screen lock. Set the lock again. |
| 8.3 | Run `adb shell dumpsys deviceidle whitelist` before Lock down. | Homeward is in the list. If not, do the battery step in the set-up guide again. |

## 9. The SOS on the child's phone

Use a drill, unless the test says otherwise. A drill starts only from the practice button in Homeward, ends by itself
after five minutes, and ends when the phone restarts. The notification and the Quick Settings tile start a **real**
SOS: for those tests tell the other parent first, and end it from a parent's phone. **(repeat)**

| # | Do this | You should see |
| - | - | - |
| 9.1 | Start a drill. Turn the display off, put the phone in a pocket and walk for four minutes. | Sound and video keep arriving on the parents' phones, with no gap longer than about a minute. Play the last ones. |
| 9.2 | Lock the phone. Open the SOS page from the notification, then from the Quick Settings tile. Go back **without holding the button**. | The page opens each time without the PIN. Nothing is sent. |
| 9.3 | During a drill, receive a call on the child's phone and talk for a minute. | The call works. The recording may be silent during it, and goes on afterwards. |
| 9.4 | During a drill, open the camera app on the child's phone. | Video may stop. Sound and location go on, and video returns after the camera app is closed. |
| 9.5 | Start a **real** SOS. Restart the child's phone and do **not** enter the PIN. | The SOS goes on by itself. Write down which of location, sound and video came back, and how long each took. The phone may refuse the camera or the microphone until it is unlocked. |
| 9.6 | While the phone from 9.5 is still locked, end the SOS from a parent's phone. Then enter the PIN. | It goes on until the PIN is entered, and ends then. Nothing on the child's lock screen says that a message is waiting. |
| 9.7 | Turn off Wi-Fi and mobile data, start a drill, wait five minutes, and turn them on again. | The alert arrives at once, then everything that was recorded meanwhile. |
| 9.8 | With numbers set for SOS texts, and Wi-Fi and mobile data off, start a drill. | After about 20 seconds a text arrives that says it is a drill. Look at the map link in it. |
| 9.9 | Run a **real** SOS for 30 minutes on battery. | Write down the battery used, and whether the phone grew hot. |
| 9.10 | Make every setting in **Settings to make by hand**. In a quiet room start a **real** SOS with the ringer on, and listen as the display goes dark. | No sound at all. If the phone clicks as it locks, the screen locking sound is still on. |
| 9.11 | Start a drill and leave it alone. | The child's phone says that practice is running, with a button to stop it. It ends by itself after five minutes, and the parents' phones say that it has stopped. Do it again with the button. |
| 9.12 | Start a **real** SOS. Answer it on both parents' phones. Then hold the button on the child's phone again. | Both parents' phones sound again, as for a new SOS. |
| 9.13 | Fill the child's phone until less than 1 GB is free, then start a drill. | The alert, the place and the sound arrive. Video may stop. The parents' phones name the problem. |
| 9.14 | Turn the internet off from a parent's phone. Indoors, away from windows, restart the child's phone, unlock it, and start a drill. | A place arrives within about a minute, though its circle may be large. If none arrives, look at 3.11. Compare with the internet on. |

## 10. Location and staying connected

| # | Do this | You should see |
| - | - | - |
| 10.1 | Open the map on a parent's phone while the child walks outside with the phone locked. | The place moves every few seconds. The circle fits what you can see. |
| 10.2 | Close the map. Wait an hour, then look at the battery used by Homeward on the child's phone. | No more than a few per cent. Write it down. |
| 10.3 | Leave all phones unused and off the charger overnight. Send a message in the morning before touching any of them. | It arrives within a minute on each. |
| 10.4 | Restart the relay. | Every phone reconnects within about five minutes without being touched. |
| 10.5 | Turn Battery Saver on on the child's phone. | The parent's phone names it as a problem within a few minutes, and the problem goes away when it is off. |
| 10.6 | In **Settings to make by hand**, check that **Network location** is on. With the internet **off**, look at the child's place from indoors. | The place is kept up to date, with its age. |

## 11. The alert on parents' phones

| # | Do this | You should see |
| - | - | - |
| 11.1 | Lock a parent's phone, set it to silent, turn Do Not Disturb on, and start a drill on the child's phone. | It sounds aloud and the alert covers the lock screen. Press the power button without answering: the display comes on again within half a minute. If not, look at the health check in Homeward, then do this again. |
| 11.1a | Let the family's phones show a message or two, and do not clear them. Then do 11.1 again. | The same. Android 16 silences an app's second notification unless the app takes care, so this is worth a look. |
| 11.2 | Restart a parent's phone and do not enter the PIN. Start a drill. | It sounds the siren, and the lock screen says to unlock the phone because it could be an SOS. It cannot say who or where. Press Unlock and enter the PIN: the alert opens, and the siren goes on until you answer it. **This one matters: if the phone stays silent, report it.** |
| 11.2a | Do 11.2 again, and press "I'm OK" on the child's phone instead. | The same siren. It stops when you unlock the phone, because then Homeward can see that it is not an SOS. |
| 11.3 | Look for the 999 button in the alert. | A drill says that there is none. The button itself is **not tested**: do not try it, because one wrong press would ring 999. |
| 11.4 | Look at the map and the recordings. Compare the place with where the child is. | The place is right. Sound and video play. |
| 11.5 | Answer on one parent's phone, then end the drill on the other. | Answering silences one phone only, and the other shows who answered. Ending silences both. |
| 11.6 | Remove a test phone from the family during a drill. | Homeward warns you first, and asks for your PIN. The removed phone gets nothing more, and the parents' phones can still close the alert. |
| 11.7 | In the Do Not Disturb settings, do **not** let alarms through. Turn Do Not Disturb on. Look at the health check, then start a drill. | The health check names it, and its siren test says that the siren is muted. Write down whether the drill is heard. Let alarms through again and do 11.1. |
| 11.8 | During a drill play the recording, and ring the other parent while it plays. Talk for a minute. | The picture goes on without sound, and a line says that sound is off during your call. Afterwards the sound comes back at the newest part. |
| 11.9 | Press **Add a phone**, **Remove** and **Leave the family**, and cancel the question for the PIN each time. | Nothing is shown or changed. A fingerprint is not accepted. |
| 11.10 | Add a phone to the family from one parent's phone. | The other parent's phone, and for a new parent each child's phone, say who was added, by whom and when, until somebody presses "I have seen this". |

## What an emulator covers

**These emulator tests have never been run.** They were written and compiled on a computer without an emulator. They run
for the first time when this repository is next built on GitHub, in the job "Android on an emulator". Until that job has
passed, they prove nothing, and some of them may need correcting first.

The job uses plain Android 16, makes Homeward Device Owner, and lets it talk to the real relay. The numbers are those of
the tests above. "Partly" means that the rest of that test still needs a phone.

| What the emulator checks | Tests above |
| - | - |
| Homeward gives itself location, camera, microphone, notifications and texts, and they cannot be taken away | 1.2 |
| Every restriction is on, and the ones that would touch calls, texts or sharing a location are not. The emulator asks Android for the list. It does not try each switch in Settings | 1.4, 1.5 and 1.7, partly |
| Homeward cannot be uninstalled or stopped by force, and no app can be installed | 1.6; 6.1, partly |
| The keys are in Android's Keystore and cannot be taken out. Messages and recordings are signed and sealed with them | - |
| Internet on: other apps connect, and the name `one.one.one.one` is refused | 2.2 and 2.4, partly |
| Internet off: another app and the computer's shell cannot connect, and Homeward can | 3.1 and 3.2, partly |
| Internet off: the same right after Homeward is killed, and it comes back by itself | 3.7, partly |
| Internet off: the same after a restart, before and after the PIN | 3.5, partly |
| No other app can start an SOS, and opening the SOS page sends nothing | 9.2, partly |
| Holding the button starts an SOS and turns the display off. Sound and video then keep arriving while it is dark. Each piece is sealed at the relay, opens for a parent, and plays to its end | 5.5 and 9.1, partly |
| The SOS goes on after Homeward is killed | 5.6, partly |
| The SOS goes on after a restart, before the PIN. Whether sound and video come back before the PIN is written down, not judged. After the PIN they must | 9.5, partly |
| When a parent ends the SOS, the camera and the microphone stop | 11.5, partly |
| The recovery code takes Homeward off. No restriction and no always-on VPN is left, other apps connect, and Homeward can be uninstalled | 7.8; 7.6, 7.7, 7.9 and 7.11, partly |
| Two messages on a child's phone: Android 16 silences neither for being one of several | 5.4 and 11.1a, partly |
| On a parent's phone that is locked with a PIN, with another notice of Homeward showing, a drill sounds the siren on the alarm channel and covers the lock screen. If the display is turned off before anybody answers, it comes on again. Answering stops the siren, and in Do Not Disturb the sound of the notification as well | 11.1 and 11.1a, partly |
| Android has a dialler for the button in the alert. The test only asks which app would open, for an ordinary number kept for drama. It opens no dialler and calls nobody | 11.3, partly |

All of this still needs a real phone:

- **GrapheneOS.** The emulator has plain Android. GrapheneOS has a Network permission, its own network location and its own
  changes to what apps may do in the background (1.3, 3.11, 9.14, 10.6, and all of section 8).
- **Vanadium.** The emulator does not have it. Nothing in section 4 is covered.
- **A real camera and microphone.** The emulator's camera shows a drawn picture and its microphone hears silence. Whether a
  recording can be seen and heard, and how warm the phone gets, needs 9.1, 9.3, 9.4, 9.9 and 9.10.
- **Real radios.** There is no mobile network, no text message, no call and no walk out of range. Sections 5 and 10, and
  9.7 and 9.8, are not covered.
- **The way to the relay.** Debug builds may use plain http only inside the phone, so the emulator's relay traffic goes
  through the USB debugging link, around the block. That Homeward's own traffic may pass the block is checked apart from
  that, with a small connection under Homeward's name. Only 5.4 to 5.7 show both together.
- **Time.** The job lasts minutes. Overnight, a low battery and Doze are not covered (2.7, 3.6, 10.2, 10.3).
- **Lock down.** It turns off the USB debugging that the job depends on, so it is not used (7.4, 7.5).
- **Do Not Disturb, silent mode, and a parent's phone that has restarted** (11.1, 11.2, 11.7).

A pass on the emulator is a reason to expect a pass on the phone. It is never a reason to leave a test on this page out.

## What no test here can prove

- That the internet block and the filter cannot be beaten. An app with an address built in can reach another
  resolver while the internet is on. A child who borrows another phone has none of these limits.
- That a site on your list is suitable today. Sites change.
- That an SOS gets out where there is no signal at all.

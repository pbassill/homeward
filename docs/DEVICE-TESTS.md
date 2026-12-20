# Tests on a real phone

Homeward's automated tests run on a computer. They show that the app makes the right decisions and gives
Android the right instructions. They cannot show what a real phone then does. This page lists what is still
**unproven**, as steps a parent can follow.

Nobody has run these tests yet. Until you have, treat each item as "should work", not "works".

This page covers the controls on the child's phone: set-up, internet times, websites, app installs and
removing Homeward. Section 5 checks only that those controls do not get in the way of an SOS, a call or a text.

## Before you start

- **Never call 999 as a test, and never ask a child to.** Where a test needs a call, ring the other parent.
- Use the child's phone before you hand it over. Allow about two hours, and an overnight wait for test 3.6.
- Have ready: both parents' phones, home Wi-Fi, a SIM with mobile data in the child's phone, the recovery
  code on paper, and the computer you used for set-up.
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
| 1.9 | Look at the lock screen and at Settings. | Somewhere the phone says it is managed. Homeward is not hidden. |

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
| 3.10 | With a schedule set, travel to another time zone, or wait for the clocks to change. | Bedtime still follows the time zone chosen on the parent's phone. |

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
| 7.5 | Under **Lock down**, type the recovery code to allow USB debugging again. | Developer options can be switched on. Do the Lock down step again. |
| 7.6 | Turn the internet off from a parent's phone. Then take the SIM out, turn Wi-Fi off, and take Homeward off with the code. | It works with no connection, and says that all restrictions have been lifted. |
| 7.7 | Turn Wi-Fi on. Open `https://example.com` in Vanadium. | It loads. |
| 7.8 | Open Settings, Network and internet, VPN. | Homeward is not always-on and "Block connections without VPN" is off. If either is still on, switch it off, and report it. |
| 7.9 | Go through 1.2 to 1.6 again. | Nothing refuses any more. |
| 7.10 | Choose **Leave the family**, then uninstall Homeward. Restart the phone. | It uninstalls. The internet, calls and texts still work. |
| 7.11 | Set the phone up again from the beginning, as in the set-up guide. | It works as it did the first time. |

### If the recovery code is lost

| # | Do this | You should see |
| - | - | - |
| 7.12 | Only on a phone with nothing on it that you need. Turn it off. Hold power and volume down, choose Recovery mode, then Wipe data. | **This erases the phone.** Write down whether it works. It is expected to, because the restriction covers only the button in Settings. If it does not, the paper with the code is the only way out, so keep two copies. |

## 8. Settings by hand

| # | Do this | You should see |
| - | - | - |
| 8.1 | Go through **Settings to make by hand** in Homeward. | Each setting is where the text says. Names move between GrapheneOS versions: report any that you cannot find. |
| 8.2 | Remove the screen lock for a moment and open that page. | It warns that there is no screen lock. Set the lock again. |
| 8.3 | Run `adb shell dumpsys deviceidle whitelist` before Lock down. | Homeward is in the list. If not, do the battery step in the set-up guide again. |

## What no test here can prove

- That the internet block and the filter cannot be beaten. An app with an address built in can reach another
  resolver while the internet is on. A child who borrows another phone has none of these limits.
- That a site on your list is suitable today. Sites change.
- That an SOS gets out where there is no signal at all.

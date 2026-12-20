# Set up the phones

Allow about an hour for the parents' phones and an hour for each child's phone. Run the
[relay](../relay/README.md) first: you need its address and its setup token.

Order: first parent's phone, second parent's phone, then each child's phone.

## 1. Get the app

There is no ready-made download yet, so you build the app and sign it with **your own key**. A phone only accepts updates signed with the same
key, so keep the key file and its password somewhere safe, with a backup. Never put either in this repository.

1. Make a key, once. It asks you to choose a password:

   ```
   keytool -genkeypair -keystore homeward.jks -alias homeward -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Create `android/keystore.properties`. Git ignores it.

   ```
   storeFile=../homeward.jks
   storePassword=...
   keyAlias=homeward
   keyPassword=...
   ```

3. In `android/`, run `./gradlew :app:assembleRelease`. The app is `app/build/outputs/apk/release/app-release.apk`.

You also need `adb`, from Google's [platform tools](https://developer.android.com/tools/releases/platform-tools).

## 2. Parents' phones

1. Turn on USB debugging, connect the phone, and run:

   ```
   adb install app-release.apk
   adb shell dumpsys deviceidle whitelist +io.github.pbassill.homeward
   ```

   The second command lets Homeward stay connected while the phone sleeps. **Without it an SOS may arrive late.**
2. First phone: open Homeward, choose **Start a new family**, and enter the relay's address and setup token.
   Then clear the token on the relay, as its guide says.
3. Second phone: on the first, open **Family**, then **Add a phone**, then **A parent's phone**. On the second, choose **Join a family** and scan the code.
4. On both, open the health check and fix everything it lists: notifications, full-screen alerts, Do Not Disturb access, and letting alarms
   through Do Not Disturb. Use its siren test.
5. On both, set a screen lock. Homeward asks for its PIN before a phone is added to the family or removed.
6. In Settings, Security and privacy, Exploit protection, set **Auto reboot** to 72 hours, or off. **After every restart, unlock the phone once.** Until then it
   cannot read an SOS. It does sound the siren for anything that a child's phone sends, because that could be an SOS, but it cannot say who or where.
7. Turn USB debugging off again.

## 3. Children's phones

**This erases the phone.** Save anything you want to keep.

1. Erase the phone, then go through GrapheneOS's first screens. **Do not add accounts, users or a private space**: the
   next steps fail if there are any. Set a PIN that the child knows.
2. Turn on USB debugging, connect the phone, keep it unlocked, and run these one at a time:

   ```
   adb install app-release.apk
   adb shell dpm set-device-owner io.github.pbassill.homeward/.guard.AdminReceiver
   adb shell dumpsys deviceidle whitelist +io.github.pbassill.homeward
   ```

   The second must answer **Success**. If it does not, erase the phone and start again from step 1.
3. Install any other apps the child needs now, or later during an install window. **No other browser**: Homeward switches any browser but
   Vanadium off, because it cannot check that the website list works there.
4. On a parent's phone open **Family**, **Add a phone**, **A child's phone**. On the child's phone choose **Join a family** and scan the code.
5. Follow the set-up screens on the child's phone. They cover the recovery code, the settings no app can make for you, and checking the browser.
   **Write the recovery code on paper.** It is shown once, and it is the way to remove Homeward without erasing the phone.
   Two of the settings matter most in an SOS. **Network location** has to be on, because indoors it is often the only way to find the phone. The
   **screen locking sound** has to be off, because an SOS locks the screen.
6. Add the SOS widget to the home screen. Show the child the other ways in too: the app, the quick settings tile and the lock screen.
7. On a parent's phone choose the website kinds, add your own sites, and set the internet times. Add both parents' numbers for backup texts if
   you want them. These texts are not encrypted.
8. Do a **drill** with the child and both parents.
9. Do the [tests](DEVICE-TESTS.md), then press **Lock down**. It turns USB debugging off, so leave it until last.

## 4. Looking after it

- **About once a week**, open an install window from a parent's phone, so that the child's apps and browser can update. Hold the phone yourself
  until it closes: while it is open, anybody who has the phone can install anything.
- **When the browser has updated**, Homeward asks for the website check again, on the child's phone.
- **After each GrapheneOS update**, repeat the tests marked **(repeat)**, above all the website check.
- **To update Homeward** after Lock down, use the recovery code under **Lock down** on the child's phone. For 30 minutes the computer can then
  install the new version. Lock down again afterwards.
- **Every month or so**, do a drill. It ends by itself after five minutes.
- **If a phone is lost**, remove it under **Family**. If it was lost unlocked, or if somebody may have photographed a pairing code, start a new
  family and pair every phone again: the keys in them never run out.
- **If a parent's phone says that the family has changed** and you do not know why, remove the phone that was added, and ask the other parent.
- **If a new parent's phone says that the rules have not arrived**, open Homeward on the other parent's phone and leave it connected for a minute.

## 5. Remove Homeward

On the child's phone open **For parents** and use the recovery code. It works with no internet. Then press **Leave the family**: until you do,
the phone no longer sends its place by itself, but its SOS button still works and still sends recordings and places to the parents. If the phone
is in no family any more, the first screen offers the same. If the code is lost, erasing the phone from its recovery menu might work.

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
4. On both, open the health check and fix everything it lists: notifications, full-screen alerts, Do Not Disturb access. Use its siren test.
5. Turn USB debugging off again.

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
3. Install any other apps the child needs now, or later during an install window.
4. On a parent's phone open **Family**, **Add a phone**, **A child's phone**. On the child's phone choose **Join a family** and scan the code.
5. Follow the set-up screens on the child's phone. They cover the recovery code, the settings no app can make for you, and checking the browser.
   **Write the recovery code on paper.** It is shown once, and it is the way to remove Homeward without erasing the phone.
6. Add the SOS widget to the home screen. Show the child the other ways in too: the app, the quick settings tile and the lock screen.
7. On a parent's phone choose the website kinds, add your own sites, and set the internet times. Add both parents' numbers for backup texts if
   you want them. These texts are not encrypted.
8. Do a **drill** with the child and both parents.
9. Do the [tests](DEVICE-TESTS.md), then press **Lock down**. It turns USB debugging off, so leave it until last.

## 4. Looking after it

- **About once a week**, open an install window from a parent's phone, so that the child's apps and browser can update.
- **After each GrapheneOS update**, repeat the tests marked **(repeat)**, above all the website check.
- **Every month or so**, do a drill.
- **If a phone is lost**, remove it under **Family**. If it was lost unlocked, pair every phone again.

## 5. Remove Homeward

On the child's phone open **For parents** and use the recovery code. It works with no internet. If the code is lost, erasing the phone
from its recovery menu might work.

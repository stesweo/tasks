# Tasks

A D-pad-first Google Tasks client for the Qin F21 Pro, styled like the Clock and Calendar apps.
It uses the official Google Tasks API and does not need Google Play Services.

## One-time setup
1. **GitHub secrets** (Settings > Secrets and variables > Actions): `KEYSTORE_BASE64`,
   `KEYSTORE_PASSWORD`, `KEY_ALIAS`, the same values as for Clock. Never commit the key.
2. In [Google Cloud Console](https://console.cloud.google.com/): create a project and enable the
   **Google Tasks API**.
3. Under **Google Auth Platform**, set up the consent screen (External), then **publish the app**
   ("In production"). Left in "Testing", Google signs you out every 7 days. No verification is
   needed for your own use; sign-in shows an "unverified app" warning (Advanced > continue).
4. Create an OAuth client of type **Android** with package `app.qintasks` and your signing key's
   SHA-1 (shown in each Actions run summary).
5. In that client's **Advanced settings**, turn on **Enable custom URI scheme**. Changes can take
   a while to apply.
6. Add the client ID as a repository **variable** named `GOOGLE_CLIENT_ID` and rebuild.
   Then press SIGN IN on the phone.

## Keys
| Where | Keys |
|---|---|
| Tasks | OK: done / not done - *: edit - 0: new - 1: star - Left/Right: switch list - 2/8: reorder (sort by My order) |
| Menu | OK on the title box, * when not on a task, or the Menu key |
| Editor | OK: change - Date and Deadline: Left/Right by a day, OK picker, 0 clear - Time: Left/Right 30 min or type 4 digits - Back: save |

Left/Right goes through every list, then **All tasks** and **Starred**.

## Syncing
Changes are saved on the phone first and sent right away. Offline ones are sent the next time the
app is opened (or with "Sync now"). Nothing runs in the background.

## Kept on the phone only
The Tasks API cannot store **time, repeat, star or deadline**, so these stay on this phone and are
removed when you sign out or uninstall. A repeating task creates its next copy when you tick it off
here. There are no reminders.

## Releases
Every push to `main` runs the sync tests, builds a signed APK and publishes it as a release.

The font is Cascadia Mono by Microsoft, under the SIL Open Font License (`app/src/main/assets/OFL.txt`).

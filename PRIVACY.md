# Privacy policy

Last updated: 22 December 2026

Contour is an offline Android app. It has no network access. You decide when to share a profile or a report.

- **No internet.** The app does not request the internet permission, so it cannot send or receive data over
  a network.
- **No analytics, ads, crash reporting or accounts.** None of these are built in.
- **Your profiles stay on your phone.** EQ profiles and settings are stored in the app's private storage.
  App data is excluded from Android cloud backup and device-to-device transfer. Contour also makes local
  copies of library files under `Android/data/<package>/files/backup/` in its app-specific external files
  directory (including a pre-v1 copy and optional review dumps). These are not cloud backups or a substitute
  for exporting profiles; they remain readable through a connected computer while the app is installed.
  Existing copies are not deleted by this policy. Uninstalling the app normally deletes app-specific data,
  including those local copies.
- **USB.** Over USB, the app talks only to the DAC you plug in, and only after you allow access in Android's USB permission
  dialog. It reads the DAC's EQ settings and changes them only when you ask. The app can also show the USB Audio
  mode (either the one the DAC reports or the one listed in its USB descriptors) and the firmware version if the DAC
  provides it. If Contour does not support your DAC yet, the app does not open it until you tap ADD or CHECK.
- **Bluetooth.** Contour can change the EQ of a SnowSky RETRO NANO over Bluetooth. For that it asks for Android's
  Nearby devices permission (Bluetooth connect) the first time you tap TAP TO CONNECT, not when the app starts. It
  looks for the RETRO NANO only among the devices you paired in Android's Bluetooth settings, opens a connection to it
  only while it reads or changes the EQ, and closes it a second later and when you leave the app. It does not search
  for other devices and does not use Bluetooth for location. If you do not allow it, Contour works as before with USB
  DACs.
- **DACs you add yourself.** When you tap ADD, Contour reads the EQ that is on the DAC. When you tap TEST EQ, it first
  saves a copy of that EQ on your phone, then sends a test EQ to the DAC, checks it and puts your EQ back. After that
  the copy is deleted. When you tap ADD TO CONTOUR, the app keeps the name of the DAC, its USB ID, the number of its
  bands, the report and the last EQ you send to it before unplugging, with each newer send replacing the earlier one
  until the DAC is unplugged. It needs them to work with the DAC and to check if the EQ stayed after unplugging. All
  of this is kept in the app's private storage on your phone. REMOVE FROM CONTOUR deletes it, and so does uninstalling
  the app.
- **DAC factory reset.** Before a factory reset, Contour saves a copy of the DAC's USER slots, their names and its
  settings as a text file in the app's private storage, so it can write them back afterwards. Uninstalling the app
  deletes it.
- **Clipboard.** When you open the new-profile sheet, the app reads the clipboard on the phone to offer pasting an
  EQ profile, and reads it again if you plug in a different DAC while the sheet is open. Nothing leaves the phone.
- **Sharing.** If you use SHARE on a profile, Android's share sheet sends the profile text to the app you pick.
- **Files.** SAVE .TXT writes a profile to the file and place you pick in Android's file dialog, and BACKUP writes
  all your profiles to one file at the place you pick there. When you open or share a .txt file with Contour, it
  reads only that file, shows you what it found and imports it after you confirm; OPEN FILE in the new-profile sheet
  reads the file you pick, and RESTORE FROM BACKUP, under it, reads only the backup file you pick. The app has no
  storage permission.
- **Permissions.** Vibration, for haptic feedback. Nearby devices (Bluetooth connect), only for the RETRO NANO over Bluetooth (see
  Bluetooth above). Access to the DAC is granted in Android's USB dialog (see USB above). Nothing else.
- **Device reports.** You can report an unsupported DAC at contoureq.app/add. ADD TO CONTOUR keeps the report
  on your phone so you can include the result of unplugging and reconnecting the DAC.
  - **On your phone.** Tap REPORT or SEND REPORT to review the report in your browser. A short report travels
    in the part of the link after the `#` sign. If the link would exceed 6,000 characters or the report includes
    a replay, Android asks where to save a JSON file instead. After saving, choose that file on the page that
    opens. Cancelling the save dialog opens no page and shares nothing. You can delete the saved file yourself.
    If Android has no file picker, you can share the file with an app you choose. A cloud folder or another
    app may transfer your file under its own privacy policy. Contour keeps a temporary copy in its private cache
    during the save and removes it afterwards. For sharing, it gives the chosen app temporary read access
    through Android's FileProvider and clears the cached copy the next time you export a report file.
  - **What's in the report.** The link and file can include the DAC's name, maker, USB ID, USB and HID
    descriptors, chip family, firmware, diagnostic messages exchanged with the DAC, EQ bands and preamp,
    test results and your answers about the DAC. They also include your phone model, Android version and
    Contour version. A file can include a filtered recording of the commands and replies
    (`contour-replay-v1`), with details such as their order, timing and transport. It contains no audio.
    Contour leaves out serial number and Bluetooth address fields, slot names, local file paths, your
    profile library and contact details. Keep personal information out of your answers.
    A report made after a TEST EQ also contains a random number made for that one test. If the DAC has a USB
    serial number, the report also contains a one-way code that the app makes using the random number and the
    serial number. This lets the developer tell that the checks before and after unplugging were made on the
    same DAC. The code is different for every test, and the serial number itself is not in the report.
  - **On a computer.** Check DAC reads hardware details through your browser. If you choose the optional
    write test, the page backs up your EQ, applies a small cut to one band, reads it back and restores your
    EQ. A computer report includes browser details instead of phone details.
  - **When you send.** Your browser sends the report to the website only when you press Send report on the
    page. The website publishes the report, including any replay and the public name you choose to enter,
    in a public GitHub issue or comments in `Chronosauros/contour`. Anyone can read it.
  - **Private contact.** If you also optionally enter contact details (email address or Discord handle), that
    contact is never included in the public issue: it is stored separately in the private repository
    `Chronosauros/contour-dev`. Each comment the developer posts on your report, including any link to a test
    build for your DAC, is e-mailed to that address through the Brevo e-mail service. The contact is deleted
    once the DAC is added or whenever you ask (reply STOP, email privacy@contoureq.app or open an issue in
    `Chronosauros/contour`).
- **Links to soundblooms.com.** The About screen and the foot of the Library link to soundblooms.com, the developer's own website
  about audio gear, and the DAC page of a supported DAC links to that DAC's page there. A tap opens the page in your browser
  and tells the site only that the visit comes from Contour: `?ref=contour-app` at the end of the address, and the app's
  package name (for example `android-app://io.github.chronosauros.contour`) as the referrer your browser may pass on. Both
  are the same for everyone who taps and carry nothing about you, your phone or your DAC; they only let soundblooms.com
  count how many visits come from the app. soundblooms.com counts anonymous visits with Vercel Web Analytics, without
  cookies; its own policy is at soundblooms.com/privacy.
- **This website.** contoureq.app counts anonymous visits and clicks on the download and Discord links with Vercel Web
  Analytics, without cookies. According to Vercel, a visitor is identified only by a hash created from the request,
  which is discarded after 24 hours, and the counts are not tied to any individual or IP address.

Questions or requests to delete a private contact: email privacy@contoureq.app or open an issue at https://github.com/Chronosauros/contour/issues.

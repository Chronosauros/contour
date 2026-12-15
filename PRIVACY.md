# Privacy policy

Last updated: 15 December 2026

Contour is an offline Android app. It collects no personal data and sends nothing anywhere.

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
  dialog. It reads the EQ settings of the DAC and changes them only when you ask it to. If Contour does not support
  your DAC yet, the app does not open it until you tap ADD or CHECK.
- **Bluetooth.** Contour can change the EQ of a SnowSky RETRO NANO over Bluetooth. For that it asks for Android's
  Nearby devices permission (Bluetooth connect) the first time you tap TAP TO CONNECT, not when the app starts. It
  looks for the RETRO NANO only among the devices you paired in Android's Bluetooth settings, opens a connection to it
  only while it reads or changes the EQ, and closes it a second later and when you leave the app. It does not search
  for other devices and does not use Bluetooth for location. If you do not allow it, Contour works as before with USB
  DACs.
- **DACs you add yourself.** When you tap ADD, Contour reads the EQ that is on the DAC. When you tap TEST EQ, it first
  saves a copy of that EQ on your phone, then sends a test EQ to the DAC, checks it and puts your EQ back. After that
  the copy is deleted. When you tap ADD TO CONTOUR, the app keeps the name of the DAC, its USB ID, the number of its
  bands, the report and the first EQ you send to it. It needs them to work with the DAC and to check if the EQ stayed
  after unplugging. All of this is kept in the app's private storage on your phone. REMOVE FROM CONTOUR deletes it,
  and so does uninstalling the app.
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
- **Device reports.** When Contour does not support a DAC you plug in, it can help you report it through the Add a DAC
  page at contoureq.app/add. On a phone, ADD TO CONTOUR, SEND REPORT and REPORT open that page in your browser. The
  link carries the report: the hardware details, the EQ that Contour read from the DAC and the result of TEST EQ.
  There are no contact details in it. Nothing leaves the phone until you press Send report on the web page. The app
  itself still has no internet access: your browser sends the report. On a computer, pressing Check DAC reads hardware
  details through the browser; if you choose to run the optional safe write test, the page backs up your current EQ
  first, temporarily writes a small cut to a single band and checks read-back, then restores your original EQ. When
  sent, the website posts a public GitHub issue in the public repository `Chronosauros/contour` with the DAC's name,
  maker, USB ID, USB and HID descriptors, chip family, currently read EQ bands and preamp, optional write-test result,
  your phone model and Android version (or browser details), the Contour version and the optional public name you
  typed; there is no serial number and no profile library in it. If you also optionally enter contact details (email
  address or Discord handle), that contact is never included in the public issue: it is stored separately in the
  private repository `Chronosauros/contour-dev`. Each comment the developer posts on your report is e-mailed to that
  address through the Brevo e-mail service, together with test builds for your DAC. The contact is deleted once the DAC
  is added or whenever you ask (reply STOP, email privacy@contoureq.app or open an issue in `Chronosauros/contour`).
- **Links to soundblooms.com.** The About screen and the foot of the Library link to soundblooms.com, the developer's own website
  about audio gear, and the DAC page of a supported DAC links to that DAC's page there. A tap opens the page in your browser
  and tells the site only that the visit comes from Contour: `?ref=contour-app` at the end of the address, and the app's
  package name (for example `android-app://io.github.chronosauros.contour`) as the referrer your browser may pass on. Both
  are the same for everyone who taps and carry nothing about you, your phone or your DAC; they only let soundblooms.com
  count how many visits come from the app. soundblooms.com counts anonymous visits with Vercel Web Analytics, without
  cookies; its own policy is at soundblooms.com/privacy.
- **This website.** contoureq.app counts anonymous visits with Vercel Web Analytics, without cookies. According to
  Vercel, a visitor is identified only by a hash created from the request, which is discarded after 24 hours, and the
  counts are not tied to any individual or IP address.

Questions or requests to delete a private contact: email privacy@contoureq.app or open an issue at https://github.com/Chronosauros/contour/issues.

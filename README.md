# PhoneAudio
Use an Android phone as a Windows PC's speaker and mic over Wi-Fi.

## Run
On Windows, double-click `start.bat`: it sets everything up and starts the PC app. Manual steps:
1. Install VB-CABLE on the PC (https://vb-audio.com/Cable/) and reboot. Keep your normal speakers as the default output.
2. `cd pc`, `pip install -r requirements.txt`, `python server.py`. Allow it on Private networks in the firewall prompt.
3. Get the APK: push to GitHub, open Actions > Build APK > download the artifact. Or open `android/` in Android Studio.
4. Enter the PC's IP and PIN in the app. In Zoom/Discord choose "CABLE Output" as the mic.

## Notes
Use earphones to avoid echo. Keep the app open. Audio is not encrypted: use trusted home Wi-Fi only.
The PC's own speakers keep playing; lower or mute them as needed (muting may also silence capture on some PCs).

## Roadmap
Background service, auto-discovery, encryption, stereo, Oboe for lower latency, .exe packaging.

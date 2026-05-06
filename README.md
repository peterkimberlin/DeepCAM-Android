# SF-SA3857 / WiFi Look Android Viewer

Prototype Android app for SF-SA3857 / WiFi Look style MJPEG Wi-Fi camera modules.

## How to use

1. Open this project in Android Studio.
2. Build and install on an Android phone.
3. Power on the SF-SA3857 module.
4. On Android Wi-Fi settings, connect to:
   - SSID: WiFi Lookxxxx / WiFi Look+random
   - Password: 12345678
5. Return to the app.
6. Tap **Auto Find Stream**.

## What it does

- Reads current Wi-Fi gateway as camera IP.
- Scans common MJPEG ports.
- Tries common MJPEG stream paths.
- Displays JPEG frames in real time.

## Important

Android apps cannot freely join arbitrary Wi-Fi networks in the background on modern Android without using restricted APIs. This prototype opens Wi-Fi Settings so the user can connect to the camera AP, then the app detects and uses that Wi-Fi connection.

If Auto Find does not find a stream, the module likely uses a custom TCP/UDP protocol. Use Wireshark with the original WiFi Look app and look for JPEG frame bytes:

- JPEG start: FF D8
- JPEG end: FF D9

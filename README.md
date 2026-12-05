# Elena Explorer

File manager for two Android phones. Install it on both phones, pair them once, then browse the other phone's
storage and copy, cut, paste, rename, delete and transfer files between the two - on the same Wi-Fi or over the
internet.

## How it works

- Every phone runs a small HTTPS file server (foreground service) and is also a client.
- Pairing: phone A shows a QR / code, phone B scans it. The code carries the address list, a secret key and the
  certificate fingerprint. Traffic is TLS with the certificate pinned, and every request needs the secret key.
- Same Wi-Fi: found by the IP in the code, or by mDNS if the router gave a new IP.
- From outside: the app asks the router to forward its port using UPnP. If the router does not support it, forward
  the TCP port manually (the Home screen shows the exact values). A DDNS hostname can be added in Settings.
- Internet access does not work behind CGNAT (the provider shares one public IP); the app warns when it detects this.

## Build

GitHub Actions builds a signed APK on every push to `main` and publishes it as a release:

https://github.com/shadowakira88-lgtm/elenaexplorer/releases/latest/download/ElenaExplorer.apk

# Fold Duo

Animácia prechodu medzi vonkajším a vnútorným displejom Galaxy Z Fold 8 nad všetkými apkami.

APK: https://github.com/freerado-dev/foldduo/releases/download/latest/FoldDuo.apk

1. Nainštaluj APK a zapni „Fold Duo“ v Dostupnosti.
2. Plynulý režim, raz z počítača:
   `adb shell pm grant sk.freerado.foldduo android.permission.READ_LOGS`
3. Otvor apku a povoľ prístup k záznamom. Po každom reštarte telefónu to treba potvrdiť znova.
4. Skoršie prepnutie displejov (nepovinné, po reštarte telefónu znova): príkaz aj nastavenie uhlov sú v apke v kroku 3, skript v `app/src/main/assets/cover.sh`.

Založené na [Duo Open](https://github.com/marcoazeem/duo-open) (MIT), pozri LICENSE a THIRD_PARTY_NOTICES.md.

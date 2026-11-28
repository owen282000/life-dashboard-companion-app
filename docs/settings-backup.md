# Settings backup and restore

Export your configuration to a file and import it on another device. Find it on the **Health** tab, under **More > Backup and restore**.

## Contents

- [Why this exists](#why-this-exists)
- [What is included](#what-is-included)
- [Exporting](#exporting)
- [Importing](#importing)
- [File format](#file-format)
- [Files from the iPhone app](#files-from-the-iphone-app)
- [Keeping an export safe](#keeping-an-export-safe)

## Why this exists

Webhook auth headers, HMAC signing secrets and MQTT passwords are stored encrypted with a key that never leaves the device. Both the encrypted store and the webhook logs are left out of Android's cloud backup and device transfer on purpose. That keeps credentials and raw health data off Google's servers, but it also means a phone-to-phone transfer will not carry them. This export is the supported way to move a setup.

## What is included

| Included | Not included |
|---|---|
| Webhook URLs, per section | Sync watermarks (last-sync timestamps), client certificate choice |
| Custom headers, per address | Webhook logs and raw payloads |
| HMAC signing secrets, per address | Lifetime statistics |
| The sync schedule per section: interval or fixed times, days and quiet hours | Health Connect permissions |
| MQTT brokers, topics and switches | Usage access permission |
| The 41 data-type toggles | Which entities Home Assistant sends (that choice lives in the integration) |
| Data resolution per type | The Receive ledger (which readings were written, and their Health Connect IDs) |
| Daily totals, record metadata, plain HTTP, full payloads, day boundary, failure threshold | The **Notify after failed syncs** switch (the threshold is included) |
| Receive: the switch, the types, **Accept older measurements** and the source URL | |
| Phone name (MQTT) | |
| Screen Time: which apps are sent (the mode and the list) | |

Sync state is left out on purpose. Those watermarks describe how far *this* install has read from Health Connect. Restoring them on another device would make the next sync skip everything written before the imported timestamp. After an import the new device syncs from its own starting point. The Receive ledger stays behind for the same reason: on a new phone the integration offers again what was not acknowledged, and since every reading is an upsert on its own ID, that is harmless. The write permissions are Android's and are asked for again per type.

The client certificate lives in Android's credential store and never leaves it, so an export could only carry its name, which means nothing on another phone. Install the certificate on the new device and pick it again under **More > Advanced**. Android's own backup and device transfer do carry the name along with the other settings. Until you pick the certificate again, the webhook log says it is unavailable and no webhook is sent.

Permissions are granted by Android, not by the app, so you still grant Health Connect access and usage access on the new device.

## Exporting

1. Open **More > Backup and restore** on the **Health** tab
2. Choose whether to **Include secrets**
3. When secrets are included, enter a password of at least 8 characters, then enter it again
4. Tap **Export settings**, then share or save the file through the Android share sheet

**With secrets** the file is encrypted with AES-256-GCM under a key derived from your password (PBKDF2-HMAC-SHA256, 210,000 iterations). It is saved as `life-dashboard-config.encrypted.json`. There is no recovery if you lose the password: without it the file cannot be decrypted, which is why **Export settings** stays off until the two password fields match. A long password, such as four random words, is best.

**Without secrets** the file is plain JSON (`life-dashboard-config.json`) holding URLs, MQTT hosts, topics and options, but no passwords, headers or HMAC secrets. It still contains your webhook URLs, and a URL can be a credential in itself: a Home Assistant `/api/webhook/<id>` address accepts anything posted to it. Share the file only with someone you would give that access to.

## Importing

1. Open **More > Backup and restore** on the **Health** tab
2. Tap **Choose a backup file** under **Import** and pick the file
3. Enter the password when the file is encrypted
4. Check the preview, which lists what will be replaced
5. Tap **Import**

An import replaces your current configuration, so the preview shows the webhook counts, data types and broker count first, and below them what the file leaves as it is. A setting the file does not mention keeps the value on the device; it is never reset to its default because a key is missing. A file without secrets keeps the credentials already on the device rather than clearing them, so you can import a shared setup and fill in your own tokens. A broker keeps its username and password only when the file points at the same broker: the same host, port and TLS setting. Otherwise they are left empty. That way they never go to a server they were not set for, or out in plain text to a broker that used TLS.

Every address has its own headers and signing secret. A file with secrets restores each address with the ones the file has for it. A file without secrets keeps what the phone has for the same address, matched by its `id` first and by the URL second, so an address whose URL you corrected still matches; an address without a secret on the phone stays without one. An address that is new to the phone starts with the section's signing secret and no headers, like one you add by hand.

A file from before 1.28.0, or from the iPhone app, has no `destinations` and is read the way it was written: its signing secret goes to every address, and its headers to every address that is not in its `urls_without_headers`. Without headers in the file, each address keeps the headers the phone has for it, and an address new to the phone gets none.

Right after a restart the phone's secure storage can need a moment. An import then changes nothing and says so; import again a little later.

Every screen shows the imported values right away, and the imported schedule takes effect at once.

## File format

Plain exports are readable JSON:

```json
{
  "version": 1,
  "exported_at": "2026-10-04T12:00:00Z",
  "app_version": "1.31.0",
  "health": {
    "webhook_urls": ["https://example.com/health", "https://ha.example.com/api/webhook/abc"],
    "headers": {},
    "signing_secret": null,
    "sync_interval_minutes": 60,
    "sync_mode": "TIMES",
    "sync_times": "08:00,21:00",
    "sync_days": "MONDAY,TUESDAY,WEDNESDAY,THURSDAY,FRIDAY,SATURDAY,SUNDAY",
    "quiet_from": null,
    "quiet_to": null,
    "urls_without_headers": ["https://ha.example.com/api/webhook/abc"],
    "destinations": [
      { "id": "0f8e0c4e-6a43-4c55-9d6c-2b1f9a0d7e11", "url": "https://example.com/health", "format": "default", "headers": {} },
      { "id": "5b1d2a7c-91f0-4e8a-b3c4-7d6e5f4a3b21", "url": "https://ha.example.com/api/webhook/abc", "format": "default", "headers": {} }
    ]
  },
  "screen_time": {
    "webhook_urls": ["https://ha.example.com/api/webhook/abc"],
    "headers": {},
    "signing_secret": null,
    "sync_interval_minutes": 60,
    "sync_mode": "INTERVAL",
    "sync_times": "",
    "sync_days": "MONDAY,TUESDAY,WEDNESDAY,THURSDAY,FRIDAY,SATURDAY,SUNDAY",
    "quiet_from": "23:00",
    "quiet_to": "07:00",
    "urls_without_headers": ["https://ha.example.com/api/webhook/abc"]
  },
  "mqtt": {
    "shared": { "host": "mqtt.local", "port": 1883, "use_tls": false, "username": null, "password": null },
    "health_enabled": false,
    "health_use_shared": true,
    "health_base_topic": "lifedashboard",
    "health_own_broker": { "host": "", "port": 1883, "use_tls": false, "username": null, "password": null },
    "screen_time_enabled": false,
    "screen_time_use_shared": true,
    "screen_time_base_topic": "lifedashboard",
    "screen_time_own_broker": { "host": "", "port": 1883, "use_tls": false, "username": null, "password": null }
  },
  "options": {
    "enabled_data_types": ["HEART_RATE", "SLEEP", "STEPS", "WEIGHT"],
    "include_daily_totals": true,
    "include_record_metadata": false,
    "allow_http_webhooks": false,
    "keep_full_payloads": false,
    "screen_time_day_boundary_hour": 4,
    "screen_time_use_day_boundary": true,
    "screen_time_app_filter": { "mode": "BLOCKLIST", "packages": ["com.google.android.youtube"] },
    "failure_notification_threshold": 3,
    "series_resolutions": { "HEART_RATE": "FIVE_MINUTES" },
    "phone_name": "Pixel 8",
    "receive_enabled": true,
    "receive_types": ["weight", "blood_pressure"],
    "receive_older_measurements": false,
    "receive_source_url": "https://ha.example.com/api/webhook/abc",
    "theme": "system"
  }
}
```

`destinations` lists each address of the section with its own settings: `id` (stays the same when the URL is edited), `url`, `format` (always `default`, the JSON payload), `headers` and `signing_secret`. An export with secrets fills in `headers` and `signing_secret` per address; one without secrets leaves `headers` empty and `signing_secret` out. The block never holds `null`: an address without a secret has no `signing_secret` key. When a file has `destinations`, the import takes the addresses, headers and secrets from there and ignores the section keys below.

`webhook_urls`, `headers`, `signing_secret` and `urls_without_headers` are still written for a reader without destinations: Android before 1.28.0 and the iPhone app. Such a reader signs every address with the section's `signing_secret` and sends the section's `headers` to every address not in `urls_without_headers`. So `headers` is only filled in when every address with headers has the same ones, and the addresses without headers are listed in `urls_without_headers` (none when no address has headers); when two addresses have different headers, `headers` is empty and every address is listed. `signing_secret` is only filled in when every address has the same secret. An older reader then gets a 401 from a receiver whose secret it does not have, instead of sending one receiver's key to another. A backup written before `urls_without_headers` existed has none, and imports the way it always did, with the headers going to every URL.

Each section's schedule is in five keys next to `sync_interval_minutes`. `sync_mode` is `INTERVAL` (every `sync_interval_minutes` minutes) or `TIMES` (at the times in `sync_times`, `HH:mm` and comma separated). `sync_days` lists the days a sync may run, as uppercase English day names (`MONDAY`). `quiet_from` and `quiet_to` hold the quiet hours, or `null` for none. A file with none of these five keys moves only the interval and leaves the rest of the schedule as it is.

`series_resolutions` maps a data type to its resolution (`ONE_MINUTE`, `FIVE_MINUTES`, `FIFTEEN_MINUTES` or `HOURLY`) and lists only the types that do not send every record. An empty object puts every type back to every record; a file without the key leaves the resolutions as they are.

`screen_time_app_filter` holds which apps Screen Time sends: `mode` is `ALL`, `BLOCKLIST` (every app but the listed ones) or `ALLOWLIST` (only the listed ones), and `packages` the list, which is kept with `ALL` too. A backup from before the filter existed has none, and importing it leaves the filter as it is. The package names are in the file in plain text, even in a backup without secrets: they say which apps you chose to leave out or to send.

`receive_source_url` is only applied when it is one of the phone's health webhook URLs after the import: the file's own when it has `webhook_urls`, otherwise the ones already on the phone. Any other URL clears the source. A backup written before 1.20.0 has none of the `phone_name` and `receive_*` keys, and importing it leaves the phone name, the Receive switches and the ledger as they are.

`theme` is the app's appearance: `system`, `light` or `dark`. The iOS app writes the same key, so the choice moves between the two apps. A backup written before 1.25.0 has none, and importing it, or a value this version does not know, leaves the phone's choice as it is.

Headers are imported only when they can be sent: a name made of the characters HTTP allows in a header name, a value of printable ASCII without line breaks. Others are left out, and the import preview says so.

A broker is imported only when the MQTT settings would take it: a host that is a host name, an IPv4 address or an IPv6 address (no spaces, no `mqtt://`, no port after it), or empty for no broker, and a `port` from 1 to 65535. A broker that fails either check does not refuse the file: the rest is imported, the phone keeps the broker it has (host, port, TLS and credentials, which belong to that broker), and the import preview says whether the host or the port was the problem. This applies to `shared`, `health_own_broker` and `screen_time_own_broker` each on its own.

A key that is absent leaves its setting as it is on import, and so does a whole section: a file without `screen_time` keeps the Screen Time webhooks, and one without `mqtt` keeps every broker. Unknown keys are ignored on import, so a file from a newer version still restores what the installed build understands. Data types are stored by name, and names this build does not know are skipped rather than failing the import.

Encrypted exports wrap the same JSON in an envelope that records the parameters needed to decrypt it:

```json
{
  "type": "life-dashboard-encrypted-config",
  "version": 1,
  "kdf": "PBKDF2WithHmacSHA256",
  "iterations": 210000,
  "salt": "<base64>",
  "iv": "<base64>",
  "ciphertext": "<base64>"
}
```

Salt and IV are random per export, so exporting the same settings twice produces different files. The GCM authentication tag means a wrong password or an edited file is rejected outright instead of producing garbage.

The iteration count comes from the file, so it is bounded: a file asking for fewer than 100,000 or more than 2,000,000 is refused before any key is derived, as on the iPhone. Without the ceiling a crafted file could keep the import busy for minutes; without the floor it could ask for a key that is cheap to guess.

## Files from the iPhone app

The [iOS app](https://github.com/owen282000/life-dashboard-companion-app-ios) writes the same format and encrypts it the same way, so a file moves between the two apps in either direction. Its files carry `"platform": "ios"`, which this app reads to tell the two apart but does not write. They also carry `failure_notifications_enabled`, the failure notification switch, which this app has too but does not back up yet. This app ignores that one, like any key it does not know, so its own switch stays as it is.

An iPhone file has no Screen Time section, no Screen Time MQTT keys and none of the Android-only options (full payloads, the day boundary, the Screen Time app filter, resolutions, Receive). Like any key a file leaves out, they keep the values on the phone, so importing one on a phone that also syncs Screen Time leaves that setup as it is. The preview says so.

Two values in an iPhone file describe the iPhone itself. This app does not copy them, just as the iPhone app does not copy them from an Android file:

- **The MQTT base topic** `lifedashboard-ios`, the iPhone app's default. Taking it would publish this phone's sensors on the iPhone's topics, so the phone keeps its own topic. A topic the iPhone user chose is copied as it is.
- **The phone name** (`phone_name`), which names the iPhone. This phone keeps its own name.

The preview lists both when the file has them.

The data types in an iPhone file are the ones enabled on the iPhone, so the file decides only the types the iPhone app has: those are switched on or off as the file says. The types it does not have (bone mass, body water mass, basal metabolic rate, skin temperature, speed, floors climbed, elevation gained, wheelchair pushes, power, the two cadences and planned workouts) keep their state on this phone. The preview counts the types the phone ends up with, and notes that types the iPhone app does not have stay as they are. Receive and the series resolutions are not in an iPhone file at all, so they stay as they are too. What carries over the other way is in the iOS app's [settings-backup.md](https://github.com/owen282000/life-dashboard-companion-app-ios/blob/main/docs/settings-backup.md#moving-between-android-and-iphone).

## Keeping an export safe

An export with secrets grants full access to your webhook endpoints and MQTT broker. Treat the file like a password: prefer a strong password, avoid leaving it in a chat thread or a shared drive, and delete it once the new device is set up. When you only need to move non-secret settings, export without secrets instead.

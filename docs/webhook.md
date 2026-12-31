# Webhook payload reference

The Life Dashboard app sends Health Connect data and screen time to any URL that accepts a JSON POST. This page is what you need to build a receiver for it: the request and how to verify it, a working receiver in Node.js and in Python, every field per data type, and the rules for deletions, buckets, backfills and ordering. A machine-readable [JSON Schema](webhook-schema.json) (Draft 7) covers every body the app sends; validate your receiver against it. The format is written down as the [Life Dashboard Protocol](https://github.com/owen282000/life-dashboard-protocol), which is the reference: its numbered rules, test vectors and reference receivers in Python and TypeScript are there, and the schema here is an unchanged copy of its schema. The [setup guide](usage.md#your-own-webhook) shows where to enter the URL, headers and secret in the app. To let your users connect by scanning one QR code instead of typing the URL and secret, see [Pairing your own receiver](pairing.md). To see a real payload before you write any code, run [webhook-receiver.py](../scripts/webhook-receiver.py) on a laptop, as described there.

If you would rather start from a working backend, [life-dashboard-stack](https://github.com/owen282000/life-dashboard-stack) is a Docker Compose setup with an HMAC-verifying receiver, Postgres and a provisioned Grafana dashboard.

## Contents

- [Quick start for receivers](#quick-start-for-receivers)
  - [The request](#the-request) - [Verifying the signature](#verifying-the-signature) - [Receiver in Node.js](#receiver-in-nodejs-express) - [Receiver in Python](#receiver-in-python-flask) - [n8n and Node-RED](#n8n-and-node-red)
  - [Responses, retries and timeouts](#responses-retries-and-timeouts) - [Payload size](#payload-size) - [Deduplication and ordering](#deduplication-and-ordering) - [Time and number formats](#time-and-number-formats)
- [Payload overview](#payload-overview)
- [Health Connect data types](#health-connect-data-types)
  - [Activity](#activity) - [Body](#body) - [Body composition](#body-composition) - [Vitals](#vitals) - [Sleep](#sleep)
  - [Nutrition](#nutrition) - [Mindfulness](#mindfulness) - [Cycle tracking](#cycle-tracking) - [Metabolic and fitness](#metabolic-and-fitness)
- [Screen Time payload](#screen-time-payload)
- [Test ping](#test-ping)
- [Pairing your own receiver](pairing.md) (separate page)
- [Advanced semantics](#advanced-semantics)
  - [Daily totals](#daily-totals) - [Data resolution](#data-resolution) - [Deletions](#deletions) - [Records outside the read window](#records-outside-the-read-window) - [Backfill windows](#backfill-windows)
  - [Outbox and sequence](#outbox-and-sequence) - [Record metadata](#record-metadata) - [Diagnostics](#diagnostics) - [Inbound: what the integration may send back](#inbound-what-the-integration-may-send-back)
- [Older app versions](#older-app-versions)
- [Home Assistant and other backends](#home-assistant-and-other-backends)

<a id="delivery-retries-and-signing"></a>

## Quick start for receivers

### The request

The **Health** tab and the **Screen Time** tab each have their own list of webhook addresses. Every payload of a section goes to every address of that section, and each address has its own **Headers** and **HMAC signing secret (optional)** on its page: what you set for one address is never sent to another, so two receivers that check their own secret both accept the same payload.

| Part | Value |
|---|---|
| Method | `POST` to the URL as entered |
| `Content-Type` | `application/json; charset=utf-8` |
| Body | One JSON object, UTF-8 |
| `X-Signature` | `sha256=<lowercase hex>`, only when the address has a signing secret, computed with that address's secret |
| Custom headers | The address's own **Headers**, for example an `Authorization` header. An address that QR pairing added starts with none, so an address from a pairing code never receives the API keys typed for the others. |
| Client certificate | Optional mTLS. **Client certificate (mTLS)** under **More > Advanced** picks a certificate installed in Android's credential store; it is used for every webhook. |
| Server certificates | Optional, per https host, under **More > Advanced > Server certificates**: trust the CA certificates installed on the phone for that host (a private CA), or one certificate whose SHA-256 fingerprint you confirmed (self-signed). Both off by default; there is no switch that accepts any certificate. |
| Transport | HTTPS. Plain `http://` is refused unless **Allow plain HTTP webhooks** is on. |

`source` in the body says what kind of payload it is: `health_connect` or `screen_time`. A body with `"test": true` is a [test ping](#test-ping) and carries no data. The iOS app posts the same shape from Apple Health with `"source": "healthkit_ios"`, so one receiver can take both; its [payload reference](https://github.com/owen282000/life-dashboard-companion-app-ios/blob/main/docs/webhook.md) documents where it differs. The schema validates its payloads as well: besides the 41 types an Android phone sends, it declares the nine record keys only an iPhone sends (`activity_rings`, `time_in_daylight`, `walking_speed`, `walking_step_length`, `walking_asymmetry`, `walking_double_support`, `walking_steadiness`, `sleeping_wrist_temperature` and `breathing_disturbances`), `time_in_daylight_minutes` in `daily_totals`, and `source` and `uuid` on a sleep stage. An Android phone never sends those.

### Verifying the signature

With a signing secret set, every request carries:

```
X-Signature: sha256=<hex of HMAC-SHA256(key = secret, message = raw request body)>
```

- The key is the secret as the app saved it (spaces at either end are removed), as UTF-8 bytes. A secret that looks like hex is still used as text: do not hex-decode or base64-decode it.
- The message is the body bytes as they arrived. Compute the HMAC before parsing, never over JSON you parsed and serialized again: key order and number formatting would differ.
- Compare in constant time. Node's `crypto.timingSafeEqual` throws on inputs of different length, so compare the lengths first.
- Respond to a bad signature with 401. The app does not retry it, keeps the payload and the ones after it in its outbox, and delivers all of them once the secret is corrected.

The signature covers the body only. Use `uuid` and `sequence` (see [Deduplication and ordering](#deduplication-and-ordering)) to make a repeated request harmless.

<a id="example-backend-integrations"></a>

<a id="simple-expressjs-server"></a>

### Receiver in Node.js (Express)

```javascript
const crypto = require('crypto');
const express = require('express');

const SECRET = process.env.LIFE_DASHBOARD_SECRET; // as typed in the app, not decoded
if (!SECRET) throw new Error('Set LIFE_DASHBOARD_SECRET to the secret from the app');
const app = express();

// Keep the raw bytes for the signature, and accept large payloads: a backfill payload
// easily passes Express's 100 kB default, and the 413 that follows tells the app
// that you refuse this payload.
app.use(express.json({
  limit: '10mb',
  verify: (req, _res, buf) => { req.rawBody = buf; },
}));

function signatureIsValid(req) {
  if (!req.rawBody) return false;
  const expected = Buffer.from(
    'sha256=' + crypto.createHmac('sha256', SECRET).update(req.rawBody).digest('hex')
  );
  const presented = Buffer.from(req.get('X-Signature') || '');
  return presented.length === expected.length && crypto.timingSafeEqual(presented, expected);
}

app.post('/life-dashboard', (req, res) => {
  if (!signatureIsValid(req)) return res.sendStatus(401);
  res.sendStatus(204); // respond first: the app gives up waiting after 10 seconds
  setImmediate(() => {
    try { store(req.body); } catch (e) { console.error('store failed', e); }
  });
});

function store(payload) {
  if (payload.test) return; // a test ping carries no data
  // Deduplicate records on uuid; see "Deduplication and ordering".
  console.log(payload.source, payload.sequence, Object.keys(payload));
}

app.listen(3000);
```

### Receiver in Python (Flask)

```python
import hashlib
import hmac
import json
import logging
import os
import queue
import threading

from flask import Flask, request

SECRET = os.environ["LIFE_DASHBOARD_SECRET"].encode("utf-8")  # as typed in the app, not decoded
app = Flask(__name__)
jobs = queue.Queue()


def signature_is_valid(body: bytes, presented: str) -> bool:
    expected = "sha256=" + hmac.new(SECRET, body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected.encode(), presented.encode())


@app.post("/life-dashboard")
def receive():
    body = request.get_data()  # the raw bytes the signature covers
    if not signature_is_valid(body, request.headers.get("X-Signature", "")):
        return "", 401
    jobs.put(body)  # respond first, store on the worker thread
    return "", 204


def worker():
    while True:
        try:
            payload = json.loads(jobs.get())
            if payload.get("test"):
                continue  # a test ping carries no data
            # Deduplicate records on uuid; see "Deduplication and ordering".
            print(payload["source"], payload.get("sequence"), sorted(payload))
        except Exception:
            logging.exception("store failed")  # keep the worker alive for the next payload


threading.Thread(target=worker, daemon=True).start()

if __name__ == "__main__":
    app.run(host="0.0.0.0", port=3000)
```

Both receivers expect a signing secret. Without one in the app the requests carry no `X-Signature`; then remove the check and protect the URL with a header under **Headers**, such as `Authorization`, instead.

Flask sets no body limit of its own. Both receivers respond before they store, so a crash in between loses that payload; if that matters, write the raw body to disk or a durable queue first and respond after that.

To try a receiver from the phone on your own network, turn on **Allow plain HTTP webhooks** under **More > Advanced** (on either tab, it applies to both) and enter `http://<computer's address>:3000/life-dashboard`. **Send test** on the address's page then sends it one request without data, signed with its secret when it has one; **Send test** on the **Logs** tab does the same for every address. Use HTTPS for anything beyond your own network.

### n8n and Node-RED

In n8n, use a Webhook node with the HTTP method `POST`, publish the workflow, and put the node's production URL in the app. The production URL only exists while the workflow is published, and the test URL only listens while the editor waits for a test event. A sync sent to either one at another time gets a 404.

To check the signature in n8n:

1. Add the Webhook node's **Raw Body** option. The bytes as they arrived are then in the binary property `data`, next to the parsed JSON in `body`.
2. A **Crypto** node with the action **Hmac** computes the HMAC over them: switch on **Binary File**, set **Type** to SHA256 and **Encoding** to hex, and put the secret in its Crypto credential as **Hmac Secret**.
3. An **If** node checks that `{{ 'sha256=' + $json.data }}` is equal to `{{ $json.headers['x-signature'] }}`. The Crypto node writes its result to `data`, its **Property Name**.
4. Set the Webhook node's **Respond** to **Using 'Respond to Webhook' Node**, and end each branch of the **If** node in its own **Respond to Webhook** node with **Respond With** **No Data**. Under **Options**, give the one on the true branch a **Response Code** of 204 and the one on the false branch 401. Put the slow part of the workflow after the 204: the app waits at most 10 seconds.

With **Respond** on **Immediately**, n8n responds with 200 before the check runs, so a payload with a wrong signature counts as delivered.

In Node-RED, the **http in** node parses JSON before your flow sees it. Check **Do not parse request body** (Node-RED 4.1 or later) to get the raw bytes as a Buffer for the HMAC, and parse them yourself after the check. In a **function** node, add `crypto` under **Setup** > **Modules** and compare `'sha256=' + crypto.createHmac('sha256', secret).update(msg.payload).digest('hex')` with `msg.req.headers['x-signature']`. Respond with an **http response** node right away, before the slow part of the flow. A flow that lets the node parse is limited to 5 MB per request; raise `apiMaxLength` in `settings.js` to `'10mb'`.

### Responses, retries and timeouts

Any 2xx status means delivered, with [one exception for Home Assistant](#an-empty-answer-from-home-assistant). The response body of a sync is ignored, with two exceptions: a body signed in `X-Signature` can tell the app that the Life Dashboard integration took the payload, and [Receive](#inbound-what-the-integration-may-send-back) reads its measurements from the integration's.

| Status | Retried within the sync | Afterward |
|---|---|---|
| 2xx | - | Delivered |
| 3xx | A redirect on the same host is followed, at most 5 in a row, with the same POST, body, signature and headers. A Google Apps Script web app's answer is read as described [below](#google-apps-script). Any other 3xx fails without a retry. | Kept in the outbox, like a 401 |
| 400, 413, 422 | No | Kept in the outbox, but payloads queued after it are sent anyway: these say the receiver refuses this payload, not every payload. Offered again on every sync for a week, then dropped with a log row. |
| 401, 403, 404, 410 and other 4xx | No | Kept in the outbox. The outbox stops at it, so later payloads wait until the setup is fixed, then all arrive in order. |
| 408, 429, 5xx, network errors, timeouts | Yes, 3 attempts in total, 1 s and then 2 s apart | Kept in the outbox, which stops there, as with a 401 |

`Retry-After` is not read. The app waits at most 10 seconds to connect, 10 seconds without progress while sending, and 10 seconds without a byte of the response. A receiver that takes longer gets the same payload again on the next attempt, and once more from the outbox if all three time out, so respond within a few seconds and do the work afterward. A receiver that deduplicates on `uuid` and `sequence` takes such a repeat without harm.

With several URLs, a payload counts as delivered when at least one URL took it. The app does not queue it again for the others. The sync line then reads "Delivered to 1 of 2 destinations" and the **Logs** tab shows the result per URL. The outbox, redirects and the drain order are described in [Outbox and sequence](#outbox-and-sequence).

<a id="an-empty-answer-from-home-assistant"></a>

**An empty answer from Home Assistant.** Home Assistant answers a webhook it does not know with an empty `200`, for example in the first moments after a restart, before it has loaded the Life Dashboard integration. The integration itself answers every payload it takes with a [signed JSON body](#the-answer). So once the app has seen a valid one from an address, an empty 2xx from that address means "not received": it is retried and kept in the outbox like a `503`, and the log says that Home Assistant answered but the integration did not. The same happens when the integration's entry is disabled or removed, until you remove the address from the app. A valid answer is signed with the address's secret, names the request it answers, and has a number in `life_dashboard.writeback`, which only the integration sends.

An address that never gave such an answer is not affected: an empty 2xx from any other receiver, the Life Dashboard Stack included, is a delivery. The app learns it from the first sync the integration takes. Through Home Assistant Cloud, which drops the header the signature is in, it learns it from a [test ping](#test-ping), such as the one after a pairing, or from Receive. Changing the address, its secret or its headers, or removing it and adding it again, makes the app forget it; a settings export does not contain it.

### Payload size

One sync reads at most this many records per type into one payload, oldest change first:

| Types | Records per payload |
|---|---|
| Heart rate, speed, power, cycling and step cadence, steps, total calories | 1000 |
| Heart rate variability, respiratory rate, skin temperature | 500 |
| Every other type | 200 |

Heart rate, speed, power, the two cadences and skin temperature count samples and keep each record whole, so the last record can take a payload past the cap. A type with more waiting is read again for another payload in the same sync, up to 8 payloads with records per sync; the rest follows on the next sync. A backfill sends as many payloads as a 3-day window needs, up to 400. All 41 types at their caps, with [record metadata](#record-metadata) on, come to a few megabytes. Allow at least 10 MB per request, in the framework and in any proxy in front of it (nginx allows 1 MB by default, through `client_max_body_size`). A 413 is a refusal of the payload (see above), so a body limit that is too low drops data after a week.

### Deduplication and ordering

- **`uuid`** is Health Connect's own ID for a record and stays the same when the record is sent again. Store records keyed on it. The same record arrives again after a failed delivery, after a timeout, when its source edits it, and in a backfill. Heart rate, speed, power, cadence and skin temperature records hold many samples, so each sample goes out with `<record id>#<epoch milliseconds>` as its `uuid`.
- **`source`** is the package name of the app that wrote the record to Health Connect, such as `com.fitbit.FitbitMobile`. Phone and watch can each write their own copy of the same activity: use [daily totals](#daily-totals) instead of adding up records of different sources.
- **`sequence`** only goes up per install, so a payload that arrives late after a newer one can be recognized, and a payload that arrives twice has the same number both times. Skip a Health Connect payload whose `sequence` you already applied: [buckets](#data-resolution) have no `uuid`, and one that is combined twice counts its samples twice. Do not skip a payload because its number is lower than one you applied: a late payload still holds records that no later payload repeats. See [Outbox and sequence](#outbox-and-sequence).

Deduplicating on `uuid` ignores a retransmitted copy of the same record. It does not collapse separate records that share source, type, interval and value; some sources write those, with different IDs, and the app sends both because they are two rows in Health Connect. [DATA_SOURCES.md](DATA_SOURCES.md#urevo-comurevoapp) has an observed case.

### Time and number formats

- Every timestamp is UTC in ISO 8601 with `Z`, such as `2026-10-04T06:12:00Z`. The fraction varies: none, or 3, 6 or 9 digits (`2026-10-04T08:41:17.203Z`). Parse with a parser that accepts all of them.
- `date` fields are a local day as `YYYY-MM-DD`: midnight to midnight in `daily_totals`, and from the Screen Time day boundary (04:00 by default) in `screen_time`. In `daily_totals`, today's entry is a running total that grows with every sync.
- A record over a period has `start_time` and `end_time`; a record at one moment has `time`. A sleep session has `session_end_time` and `duration_seconds`: its start is `session_end_time` minus `duration_seconds`.
- To put a record on the local day it happened on, turn on [record metadata](#record-metadata): it carries the zone offset the source wrote.
- Fields listed below as number are doubles and always have a decimal point, even for whole values (`75.0`, `1840.0`). Very small or large values can come in exponent notation (`1.0E-4`). Integers never have a decimal point.

<a id="health-connect-payload"></a>

## Payload overview

A sync payload with steps and heart rate, as it arrives:

```json
{
  "timestamp": "2026-10-04T07:15:02.481Z",
  "app_version": "1.31.0",
  "source": "health_connect",
  "sequence": 1842,
  "daily_totals": [
    { "date": "2026-10-04", "steps": 1204, "distance_meters": 911.6, "active_calories": 58.2, "total_calories": 702.9 }
  ],
  "steps": [
    { "count": 412, "start_time": "2026-10-04T06:00:00Z", "end_time": "2026-10-04T07:00:00Z", "uuid": "eb52b2c4-e3f7-49f3-8f92-34ca86640305", "source": "com.fitbit.FitbitMobile" }
  ],
  "heart_rate": [
    { "bpm": 61, "time": "2026-10-04T06:58:00Z", "uuid": "708a76cb-45d3-45ea-9f8b-26d6d55d2692#1791097080000", "source": "com.fitbit.FitbitMobile" }
  ],
  "_diagnostics": {
    "steps": {
      "permission_granted": true, "page_count": 1, "raw_record_count": 96,
      "raw_min_time": "2026-09-27T07:00:00Z", "raw_max_time": "2026-10-04T07:00:00Z",
      "raw_latest_modified_time": "2026-10-04T07:01:12.904Z",
      "filtered_record_count": 1, "min_time": "2026-10-04T06:00:00Z", "max_time": "2026-10-04T06:00:00Z",
      "last_sync": "2026-10-04T06:46:30.112Z", "error": null, "own_records_skipped": 0,
      "read_from": "2026-09-27T06:46:30.112Z", "lookback_gap_from": null
    },
    "heart_rate": {
      "permission_granted": true, "page_count": 1, "raw_record_count": 2210,
      "raw_min_time": "2026-09-27T06:47:00Z", "raw_max_time": "2026-10-04T06:58:00Z",
      "raw_latest_modified_time": "2026-10-04T07:01:12.904Z",
      "filtered_record_count": 1, "min_time": "2026-10-04T06:58:00Z", "max_time": "2026-10-04T06:58:00Z",
      "last_sync": "2026-10-04T06:46:30.112Z", "error": null, "own_records_skipped": 0,
      "read_from": "2026-09-27T06:46:30.112Z", "lookback_gap_from": null
    }
  }
}
```

A record array is present only when it holds at least one record; the app never sends an empty one. The same goes for most other fields:

| Field | Type | Present |
|---|---|---|
| `timestamp` | date-time | Always: when the payload was built |
| `timezone` | string | Health Connect and Screen Time payloads, not test pings and heartbeats: the phone's IANA time zone when the payload was built, such as `"Europe/Amsterdam"`. Every time in the payload is UTC; this is the zone `daily_totals` and `screen_time` cut their days in, and with a record's `zone_offset` it tells a receiver the local day after a DST change or a trip |
| `app_version` | string | Always, such as `"1.31.0"` |
| `source` | string | Always: `health_connect`, `screen_time`, or `healthkit_ios` from the iOS app |
| `sequence` | integer | Health Connect and Screen Time payloads; not on test pings and heartbeats |
| Record arrays | array | One per [data type](#health-connect-data-types), only with records in it |
| `daily_totals` | array | Health Connect payloads with records, unless switched off: [Daily totals](#daily-totals) |
| `_resolutions` | object | When a series is bucketed: [Data resolution](#data-resolution) |
| `deleted_records`, `deletions_unavailable` | array | When there is something to report: [Deletions](#deletions) |
| `records_outside_window` | object | When there is something to report: [Records outside the read window](#records-outside-the-read-window) |
| `backfill`, `window_start`, `window_end`, `window_complete` | | Backfill payloads only: [Backfill windows](#backfill-windows) |
| `writeback` | object | Only to the Receive URL, and on a test ping with `answer` alone: [Inbound](#inbound-what-the-integration-may-send-back) |
| `_diagnostics` | object | Health Connect payloads with records, and the payload of an empty backfill window: [Diagnostics](#diagnostics) |
| `device`, `app_filter`, `screen_time` | | Screen Time payloads only: [Screen Time payload](#screen-time-payload) |
| `test`, `message` | | Test pings only: [Test ping](#test-ping) |

Every request is one of these:

| Request | How to recognize it |
|---|---|
| Sync payload | `source: health_connect`, record arrays. One sync can send several, see [Payload size](#payload-size). |
| Deletion payload | `source: health_connect` with `deleted_records`, `deletions_unavailable` or `records_outside_window` and no record arrays: a sync whose only news was a deletion. |
| Backfill payload | `"backfill": true` |
| Screen Time payload | `source: screen_time` |
| Test ping | `"test": true` |
| Heartbeat | `writeback` and nothing else besides `timestamp`, `app_version` and `source`; only to the Receive URL |

Every record carries `uuid` and `source` (see [Deduplication and ordering](#deduplication-and-ordering)), and with **Record metadata in payload** on also a [`metadata`](#record-metadata) object. The examples below leave them out unless they matter.

## Health Connect data types

One table per group. Interval types carry `start_time` and `end_time`; instant types carry `time`. All values are in the unit named, whatever unit the source app wrote them in. The types marked bucketable can be sent as one value per time window instead of per record; see [Data resolution](#data-resolution).

### Activity

| Key | Fields | Time | Bucketable |
|---|---|---|---|
| `steps` | `count` integer | interval | sum |
| `distance` | `meters` number | interval | sum |
| `active_calories` | `calories` number, kcal | interval | sum |
| `total_calories` | `calories` number, kcal | interval | sum |
| `speed` | `meters_per_second` number | instant, one object per sample | average |
| `floors_climbed` | `floors` number | interval | sum |
| `elevation_gained` | `meters` number | interval | sum |
| `wheelchair_pushes` | `count` integer | interval | sum |
| `power` | `watts` number | instant, one object per sample | average |
| `cycling_pedaling_cadence` | `rpm` number | instant, one object per sample | average |
| `steps_cadence` | `steps_per_minute` number | instant, one object per sample | average |
| `exercise` | `type` string, `duration_seconds` integer, optional `active_duration_seconds` integer, optional `kcal` and `meters` numbers, optional `segments` and `laps` arrays | interval | no |
| `planned_exercise` | `type` string, `duration_seconds` integer, `has_explicit_time` boolean, optional `blocks` array | interval | no |

```json
"steps": [ { "count": 1234, "start_time": "2026-10-04T08:00:00Z", "end_time": "2026-10-04T09:00:00Z" } ],
"distance": [ { "meters": 1523.5, "start_time": "2026-10-04T08:00:00Z", "end_time": "2026-10-04T09:00:00Z" } ],
"active_calories": [ { "calories": 245.3, "start_time": "2026-10-04T08:00:00Z", "end_time": "2026-10-04T09:00:00Z" } ],
"total_calories": [ { "calories": 1850.0, "start_time": "2026-10-04T00:00:00Z", "end_time": "2026-10-04T09:00:00Z" } ],
"speed": [ { "meters_per_second": 3.2, "time": "2026-10-04T07:12:30Z", "uuid": "7c41e0b2-5d3a-4f18-9b6e-2a8c1f0d9e47#1791097950000" } ],
"exercise": [ { "type": "56", "name": "running", "title": "Morning run", "start_time": "2026-10-04T07:00:00Z", "end_time": "2026-10-04T08:00:00Z", "duration_seconds": 3600, "kcal": 612.4, "meters": 10240.0 } ]
```

A speed record in Health Connect holds many samples, like a heart rate record: each sample is its own object, with `<record id>#<epoch milliseconds>` as its `uuid`. Running and cycling apps write it during a workout, so the samples fall inside an `exercise` session.

#### Floors climbed

```json
"floors_climbed": [ { "floors": 3, "start_time": "2026-11-14T07:00:00Z", "end_time": "2026-11-14T07:10:00Z", "uuid": "0d1f6c52-8a37-4e0b-b1c4-5f2a9e7d3c18", "source": "com.fitbit.FitbitMobile" } ]
```

`floors` is the number of floors climbed between `start_time` and `end_time`. It is a number, not an integer: Health Connect holds it as a decimal. The total per day is `floors_climbed` in [daily totals](#daily-totals).

#### Elevation gained

```json
"elevation_gained": [ { "meters": 42.5, "start_time": "2026-11-14T07:00:00Z", "end_time": "2026-11-14T07:30:00Z" } ]
```

`meters` is the height climbed between `start_time` and `end_time`; descents do not subtract. The total per day is `elevation_gained_meters` in daily totals.

#### Wheelchair pushes

```json
"wheelchair_pushes": [ { "count": 118, "start_time": "2026-11-14T07:00:00Z", "end_time": "2026-11-14T07:15:00Z" } ]
```

`count` is the number of pushes between `start_time` and `end_time`, the wheelchair counterpart of steps. The total per day is `wheelchair_pushes` in daily totals.

#### Power

```json
"power": [ { "watts": 236.5, "time": "2026-11-14T07:02:00Z", "uuid": "5b9e2f70-3c1a-4d86-9f0e-7a4c2b1d8e63#1794639720000" } ]
```

One object per sample of a power record, like speed, with `<record id>#<epoch milliseconds>` as its `uuid`. A power meter on a bike or a running watch writes it during a workout.

#### Cycling cadence

```json
"cycling_pedaling_cadence": [ { "rpm": 86, "time": "2026-11-14T07:02:00Z", "uuid": "a37c4e19-6b2d-4f05-8e1a-9d0c3b5f7a24#1794639720000" } ]
```

`rpm` is the pedalling cadence in revolutions per minute, one object per sample. Health Connect has no permission of its own for it: it is read with the permission for exercise sessions.

#### Step cadence

```json
"steps_cadence": [ { "steps_per_minute": 168, "time": "2026-11-14T07:02:00Z", "uuid": "c84d1a3f-7e52-4b90-a6d3-1f8e0b2c9d57#1794639720000" } ]
```

`steps_per_minute` is the cadence while walking or running, one object per sample. It is read with the permission for steps.

`exercise.type` is Health Connect's exercise type constant as a string of digits: `"56"` is running, `"79"` walking. The full list is in [`ExerciseSessionRecord`](https://developer.android.com/reference/kotlin/androidx/health/connect/client/records/ExerciseSessionRecord). Next to it, `name` is Health Connect's own name for that constant in lower case, such as `"running"`, `"strength_training"` or `"high_intensity_interval_training"`, so a receiver needs no lookup table; a type from a newer Health Connect than the app knows keeps its number and gets no `name`. `title` is what the user or the recording app called the session, such as `"Leg day"`, and is left out when it wrote none. The iOS app sends a name in `type` itself, such as `"running"`, from HealthKit's list, so the two apps' names do not always match.

`duration_seconds` is `end_time` minus `start_time`, pauses included. `active_duration_seconds` is the same without the pauses, and is only there when the app that recorded the workout wrote them to Health Connect, as segments of type `"39"`. Many apps write none, and then the app cannot tell whether there was a pause, so the field is left out instead of repeating `duration_seconds`. A rest between sets, type `"44"`, counts as part of the workout. The iOS app sends the workout time Apple Health gives under the same key.

`kcal` and `meters` are the session's active calories and distance: what Health Connect totals between `start_time` and `end_time` from the app that wrote the session, the one in `source`. Other apps are left out, so a phone and a watch that both counted the same run do not add up. Each is its own optional field. `kcal` is sent only while **Active calories** is switched on under **What to send** and the app has permission to read it, and `meters` only while **Distance** is switched on with its permission: a type you switched off stays out of the workouts too. A field is also left out when that app recorded none in the session. A total of 0 is left out as well, so the fields are always above 0 when present and a missing field never means a measured 0. `kcal` is rounded to 2 decimals and `meters` to 3. A receiver that does not know the fields can ignore them. An app that writes a workout's energy only as total calories gives the session no `kcal`.

A session carries what the app that recorded it wrote inside it, when it wrote anything: `segments`, one object per exercise or set with its `type`, `start_time`, `end_time` and `repetitions`, and `laps`, one per lap with its `start_time`, `end_time` and `meters`. Without them the session reads as before. A segment's `type` is Health Connect's [`ExerciseSegment`](https://developer.android.com/reference/kotlin/androidx/health/connect/client/records/ExerciseSegment) constant as a string of digits: `"51"` is a squat, `"5"` a bench press, `"44"` a rest. `repetitions` is left out when the app wrote none, and `meters` when a lap has no length. Few apps write segments; a strength app that does tells a receiver which sets were done and how many repetitions each had. The iOS app sends neither array.

```json
"exercise": [ { "type": "70", "name": "strength_training", "start_time": "2026-10-14T18:00:00Z", "end_time": "2026-10-14T18:40:00Z", "duration_seconds": 2400,
  "segments": [
    { "type": "51", "start_time": "2026-10-14T18:00:00Z", "end_time": "2026-10-14T18:01:00Z", "repetitions": 5 },
    { "type": "44", "start_time": "2026-10-14T18:01:00Z", "end_time": "2026-10-14T18:04:00Z" }
  ] } ]
```

#### Planned workouts

```json
"planned_exercise": [ { "type": "56", "name": "running", "title": "Tempo run", "notes": "Easy on the way out",
  "start_time": "2026-11-16T17:30:00Z", "end_time": "2026-11-16T18:15:00Z", "duration_seconds": 2700, "has_explicit_time": true,
  "uuid": "e15a7c08-2d4b-4f69-b3a1-6c9d0e8f2b74",
  "blocks": [
    { "repetitions": 1, "description": "Warm up", "steps": [
      { "type": "46", "phase": "warmup", "completion_goal": { "type": "duration", "seconds": 600 } } ] },
    { "repetitions": 4, "steps": [
      { "type": "46", "phase": "active", "completion_goal": { "type": "distance", "meters": 1000 },
        "performance_targets": [ { "type": "heart_rate", "min_bpm": 150, "max_bpm": 165 } ] },
      { "type": "46", "phase": "recovery", "completion_goal": { "type": "duration", "seconds": 90 } } ] }
  ] } ]
```

A workout a training app planned, from Health Connect's [`PlannedExerciseSessionRecord`](https://developer.android.com/reference/kotlin/androidx/health/connect/client/records/PlannedExerciseSessionRecord). `type` and `name` are those of `exercise`, and `title` and `notes` are left out when the app wrote none. Not every Health Connect has planned workouts yet; on a phone without them the permission is not offered and the type stays off.

- `has_explicit_time` is false when the plan only names a day. `start_time` is then noon of that day on the phone and `end_time` the planned duration later, so use the date and `duration_seconds` and not the hour.
- `completed_exercise_uuid` is the `uuid` of the `exercise` session that completed the plan, once the training app has linked one. A plan that was edited or completed arrives again under the same `uuid`.
- `blocks` are the parts of the workout in order, each done `repetitions` times and made of `steps`. A step's `type` is Health Connect's [`ExerciseSegment`](https://developer.android.com/reference/kotlin/androidx/health/connect/client/records/ExerciseSegment) constant as a string of digits, as in an exercise session's `segments`, and `phase` is `warmup`, `active`, `rest`, `recovery`, `cooldown` or `unknown`. `description` is left out when the app wrote none, and `blocks` when the plan has none.
- `completion_goal` says what ends the step, by its `type`:

  | `type` | Carries |
  |---|---|
  | `distance` | `meters` |
  | `duration` | `seconds` |
  | `distance_and_duration` | `meters` and `seconds` |
  | `steps` | `steps` |
  | `repetitions` | `repetitions` |
  | `active_calories`, `total_calories` | `calories`, in kcal |
  | `manual`, `unknown` | nothing: the user ends the step, or Health Connect does not say |

- `performance_targets` says what to hold during the step, and is left out when the step has none:

  | `type` | Carries |
  |---|---|
  | `heart_rate` | `min_bpm` and `max_bpm` |
  | `speed` | `min_meters_per_second` and `max_meters_per_second` |
  | `power` | `min_watts` and `max_watts` |
  | `cadence` | `min_per_minute` and `max_per_minute`, revolutions or steps |
  | `weight` | `kilograms` |
  | `rate_of_perceived_exertion` | `rpe`, 0 to 10 |
  | `amrap`, `unknown` | nothing: as many repetitions as possible, or Health Connect does not say |

### Body

| Key | Fields | Time |
|---|---|---|
| `weight` | `kilograms` number | instant |
| `height` | `meters` number | instant |
| `body_temperature` | `celsius` number | instant |

```json
"weight": [ { "kilograms": 75.5, "time": "2026-10-04T07:00:00Z" } ],
"height": [ { "meters": 1.82, "time": "2026-10-04T07:00:00Z" } ],
"body_temperature": [ { "celsius": 36.6, "time": "2026-10-04T07:00:00Z" } ]
```

### Body composition

| Key | Fields | Time |
|---|---|---|
| `body_fat` | `percentage` number, 0 to 100 | instant |
| `lean_body_mass` | `kilograms` number | instant |
| `bone_mass` | `kilograms` number | instant |
| `body_water_mass` | `kilograms` number | instant |

```json
"body_fat": [ { "percentage": 18.5, "time": "2026-10-04T07:00:00Z" } ],
"lean_body_mass": [ { "kilograms": 61.5, "time": "2026-10-04T07:00:00Z" } ],
"bone_mass": [ { "kilograms": 3.2, "time": "2026-10-04T07:00:00Z" } ],
"body_water_mass": [ { "kilograms": 42.0, "time": "2026-10-04T07:00:00Z" } ]
```

### Vitals

| Key | Fields | Time | Bucketable |
|---|---|---|---|
| `heart_rate` | `bpm` integer | instant, one object per sample | average |
| `resting_heart_rate` | `bpm` integer | instant | no |
| `heart_rate_variability` | `heart_rate_variability_millis` number, RMSSD in ms | instant | average |
| `blood_pressure` | `systolic` number, `diastolic` number, mmHg | instant | no |
| `blood_glucose` | `mmol_per_liter` number | instant | no |
| `oxygen_saturation` | `percentage` number, 0 to 100 | instant | average |
| `respiratory_rate` | `rate` number, breaths per minute | instant | average |

```json
"heart_rate": [ { "bpm": 72, "time": "2026-10-04T10:30:00Z", "uuid": "51b0d6a3-bf65-4a90-95dd-e6197e8104c6#1791109800000" } ],
"resting_heart_rate": [ { "bpm": 58, "time": "2026-10-04T07:00:00Z" } ],
"heart_rate_variability": [ { "heart_rate_variability_millis": 42.5, "time": "2026-10-04T03:10:00Z" } ],
"blood_pressure": [ { "systolic": 120.0, "diastolic": 80.0, "time": "2026-10-04T07:00:00Z" } ],
"blood_glucose": [ { "mmol_per_liter": 5.5, "time": "2026-10-04T07:00:00Z" } ],
"oxygen_saturation": [ { "percentage": 98.0, "time": "2026-10-04T07:00:00Z" } ],
"respiratory_rate": [ { "rate": 16.0, "time": "2026-10-04T07:00:00Z" } ]
```

A heart rate record in Health Connect holds many samples; each sample is its own object, with `<record id>#<epoch milliseconds>` as its `uuid`. Heart rate variability is RMSSD, the measure Health Connect stores. The iOS app sends SDNN, the one Apple Health stores, under the same key; the two are not the same number.

### Sleep

| Key | Fields | Time |
|---|---|---|
| `sleep` | `session_end_time` date-time, `duration_seconds` integer, `stages` array | session end plus duration |

Each stage has `stage`, `start_time`, `end_time` and `duration_seconds`. `stage` is one of `unknown`, `awake`, `sleeping`, `out_of_bed`, `light`, `deep`, `rem`, `awake_in_bed`. A session without stages has an empty `stages` array.

```json
"sleep": [
  {
    "session_end_time": "2026-10-04T06:30:00Z",
    "duration_seconds": 28800,
    "stages": [
      { "stage": "deep", "start_time": "2026-10-03T23:00:00Z", "end_time": "2026-10-04T01:00:00Z", "duration_seconds": 7200 }
    ]
  }
]
```

The session started at `session_end_time` minus `duration_seconds`, here 22:30 UTC.

### Nutrition

| Key | Fields | Time |
|---|---|---|
| `hydration` | `liters` number | interval |
| `nutrition` | `calories` (kcal), `protein_grams`, `carbs_grams`, `fat_grams`, `name`, `meal_type` and 38 nutrient fields, all optional | interval |

```json
"hydration": [ { "liters": 0.5, "start_time": "2026-10-04T08:00:00Z", "end_time": "2026-10-04T08:00:00Z" } ],
"nutrition": [
  {
    "calories": 450.0, "protein_grams": 25.0, "carbs_grams": 60.0, "fat_grams": 12.0,
    "name": "Oatmeal with berries", "meal_type": "breakfast",
    "dietary_fibre_g": 6.2, "sugars_g": 9.1, "saturated_fat_g": 2.0, "trans_fat_g": 0.0,
    "sodium_mg": 180.0, "potassium_mg": 320.0, "iron_mg": 1.8,
    "vitamin_c_mg": 8.0, "vitamin_d_mcg": 2.5, "vitamin_b12_mcg": 1.2,
    "start_time": "2026-10-04T07:30:00Z", "end_time": "2026-10-04T07:45:00Z"
  }
]
```

Every nutrient Health Connect's `NutritionRecord` holds is sent: energy from fat, fiber, sugars, the fat subtypes, cholesterol, 14 minerals and trace elements, 14 vitamins and related nutrients, and caffeine. The unit is in the key's suffix (`_g`, `_mg`, `_mcg`, `_kcal`); the fiber key is spelled `dietary_fibre_g`. A field the source app did not write is left out, while a real zero (`"trans_fat_g": 0.0`) is kept. `meal_type` is one of `breakfast`, `lunch`, `dinner`, `snack`, `unknown`. The full key list is in [webhook-schema.json](webhook-schema.json).

### Mindfulness

| Key | Fields | Time |
|---|---|---|
| `mindfulness` | `title` string, optional; `duration_seconds` integer | interval |

```json
"mindfulness": [ { "title": "Morning meditation", "start_time": "2026-10-04T06:00:00Z", "end_time": "2026-10-04T06:15:00Z", "duration_seconds": 900 } ]
```

`title` is left out when the source app wrote none.

### Cycle tracking

| Key | Fields | Time |
|---|---|---|
| `menstruation_period` | none besides the time | interval |
| `menstruation_flow` | `flow`: `light`, `medium`, `heavy`, `unknown` | instant |
| `intermenstrual_bleeding` | none besides the time | instant |
| `ovulation_test` | `result`: `positive`, `high`, `negative`, `inconclusive`, `unknown` | instant |
| `cervical_mucus` | `appearance`: `dry`, `sticky`, `creamy`, `watery`, `egg_white`, `unusual`, `unknown`; `sensation`: `light`, `medium`, `heavy`, `unknown` | instant |
| `sexual_activity` | `protection_used`: `protected`, `unprotected`, `unknown` | instant |
| `basal_body_temperature` | `celsius` number | instant |

```json
"menstruation_period": [ { "start_time": "2026-10-01T00:00:00Z", "end_time": "2026-10-05T00:00:00Z" } ],
"menstruation_flow": [ { "flow": "medium", "time": "2026-10-03T00:00:00Z" } ],
"intermenstrual_bleeding": [ { "time": "2026-10-10T00:00:00Z", "source": "com.example.cycleapp" } ],
"ovulation_test": [ { "result": "positive", "time": "2026-10-12T08:00:00Z" } ],
"cervical_mucus": [ { "appearance": "egg_white", "sensation": "medium", "time": "2026-10-12T08:00:00Z" } ],
"sexual_activity": [ { "protection_used": "protected", "time": "2026-10-11T00:00:00Z" } ],
"basal_body_temperature": [ { "celsius": 36.4, "time": "2026-10-12T06:30:00Z" } ]
```

### Metabolic and fitness

| Key | Fields | Time | Bucketable |
|---|---|---|---|
| `basal_metabolic_rate` | `kilocalories_per_day` number | instant | no |
| `vo2_max` | `vo2_ml_per_min_per_kg` number | instant | no |
| `skin_temperature` | `delta_celsius` number; `baseline_celsius` number, optional | instant, one object per sample | average |

```json
"basal_metabolic_rate": [ { "kilocalories_per_day": 1650.0, "time": "2026-10-04T00:00:00Z" } ],
"vo2_max": [ { "vo2_ml_per_min_per_kg": 42.5, "time": "2026-10-04T09:00:00Z" } ],
"skin_temperature": [ { "delta_celsius": -0.3, "baseline_celsius": 33.5, "time": "2026-10-04T03:10:00Z", "uuid": "01f1561e-0590-4560-9e3d-152b3a4d6048#1791083400000" } ]
```

Skin temperature is a delta from a baseline, as wearables write it to Health Connect. A record holds many deltas, sent one object each like heart rate samples, with `<record id>#<epoch milliseconds>` as `uuid`; `baseline_celsius` is left out when the source wrote none.

## Screen Time payload

```json
{
  "timestamp": "2026-10-04T12:00:00Z",
  "app_version": "1.31.0",
  "device": "Google Pixel 8",
  "source": "screen_time",
  "sequence": 1843,
  "screen_time": [
    {
      "date": "2026-10-04",
      "total_screen_time_minutes": 180,
      "apps": [
        { "package": "com.instagram.android", "name": "Instagram", "minutes": 45, "last_used": "2026-10-04T11:30:00Z" }
      ]
    }
  ]
}
```

`device` is the phone's manufacturer and model. `date` is the day as the app counts it: by default from 04:00 to 04:00 local time, so phone use after midnight still counts toward the day before. The hour can be changed, or the boundary switched off for midnight to midnight, under **Day starts at** on the **Screen Time** tab. Minutes are whole minutes, rounded down.

Minutes are foreground time per app, derived from Android's activity resume, pause and stop events; background time is not counted. A session also ends on screen off, keyguard and shutdown. System UI, the launcher and the time a screen saver shows are left out, and so are apps with one minute or less that day, so totals are comparable to Digital Wellbeing. Digital Wellbeing counts from midnight, so with the day boundary on (the default) the days will not match exactly.

Every sync recomputes and sends the last 7 days again from the device's event log, so store per date and let the newest payload win for that date. The newest is the one with the highest `sequence`, not the one that arrived last: a week that failed waits in the outbox and can arrive after a newer one. Store with each date the `sequence` of the payload that wrote it, and apply a day only from a payload with a higher one. Do not ignore a late week as a whole: its oldest date may be one that no newer week covers anymore.

### Use per quarter of an hour

From 1.35.0 a day can also say when the phone was in use. `slots` holds the day's foreground time per quarter of an hour, per app, cut from the same sessions as the day's minutes:

```json
{
  "date": "2026-11-19",
  "total_screen_time_minutes": 196,
  "apps": [
    { "package": "com.google.android.youtube", "name": "YouTube", "minutes": 120, "last_used": "2026-11-19T22:27:00Z" }
  ],
  "slot_minutes": 15,
  "slots": [
    {
      "start": "2026-11-19T23:15:00+01:00",
      "minutes": 12.4,
      "apps": [
        { "package": "com.google.android.youtube", "minutes": 9.1 },
        { "package": "com.whatsapp", "minutes": 3.3 }
      ]
    }
  ]
}
```

| Field | Type | Meaning |
|---|---|---|
| `slot_minutes` | integer | The length of a slot, always `15`. Present on every day that carries `slots` |
| `slots` | array | Only the quarters with use, oldest first. An empty array means the day had no use; a day without the key is not covered by this payload, so keep what you stored for it |
| `slots[].start` | string | The start of the quarter as an instant with the phone's UTC offset at that moment (`Z` when the phone is on UTC). Unlike the other times in the payload it is not written in UTC, but it is an instant all the same, so a day boundary other than midnight, a trip or a change of clock needs no special case: when the clock goes back, the hour that happens twice is four slots twice, with different offsets |
| `slots[].minutes` | number | Foreground minutes in the quarter, one decimal, every app counted. Never more than `slot_minutes` |
| `slots[].apps` | array | The apps of the quarter, most used first, each with `package` and `minutes` (one decimal). No `name`: look it up in the day's `apps` by `package` |

- **Which days carry them.** Today and yesterday on every sync. After days without a delivered payload, every day from the last one whose slots were delivered, that day included since it may not have been over then: four days without a delivery give five days of slots. Never more than the seven days a payload holds, so after more than a week without a delivery the older days are lost. All seven days on the first sync after the update to 1.35.0 or a fresh install, and again on the first Screen Time sync after **Send history** was started on the **Health** tab. Only a delivery counts, not a payload waiting in the outbox. Store slots per day and replace a day's slots as a whole, with the same `sequence` rule as the day itself.
- **Short use counts.** An app with one minute or less that day is left out of the day's `apps`, but its seconds are in the slots, so a slot can name a package the day's `apps` does not have, and the slots of a day can add up to a little more than `total_screen_time_minutes`. An app with under three seconds in a quarter rounds to 0.0 and is left out of that quarter.
- **The app filter applies.** An app that is not sent (see [Which apps are sent](#which-apps-are-sent)) is in no slot. As with the day's total, `slots[].minutes` still counts it, so a quarter in which only such apps were used stays, with an empty `apps`.
- **Size.** A day of heavy use is 40 to 50 slots, 8 to 13 KB before compression; the first payload with all seven days can be 60 to 90 KB.
- System UI, the launcher and a screen saver are in no slot, as everywhere else. MQTT does not carry slots.

### Which apps are sent

Under **Apps to send** on the **Screen Time** tab the user can leave apps out (**All except**) or send only a few (**Only**); by default every app goes out. An app that is filtered out never leaves the phone: it is not in `apps`, not on MQTT and not in the `top_apps` of the Home Assistant sensors, and its name is not in the payload in any form. With a filter on, the payload says so and each day carries one more figure:

```json
{
  "timestamp": "2026-10-04T12:00:00Z",
  "app_version": "1.31.0",
  "device": "Google Pixel 8",
  "source": "screen_time",
  "sequence": 1844,
  "app_filter": "blocklist",
  "screen_time": [
    {
      "date": "2026-10-04",
      "total_screen_time_minutes": 180,
      "filtered_screen_time_minutes": 135,
      "apps": [
        { "package": "com.whatsapp", "name": "WhatsApp", "minutes": 135, "last_used": "2026-10-04T11:52:00Z" }
      ]
    }
  ]
}
```

- `app_filter` is `blocklist` or `allowlist`, and absent without a filter.
- `total_screen_time_minutes` still counts every app, so a stored figure keeps meaning screen time; with a filter the apps no longer add up to it.
- `filtered_screen_time_minutes` is the time of the apps that are sent, absent without a filter. A day whose apps were all filtered out is still sent, with its total, no apps and 0 here.

The Home Assistant sensors follow the filter. The MQTT sensors and the [Life Dashboard integration](https://github.com/owen282000/life-dashboard-ha) (0.8.0 or newer) show the time of the apps that are sent, with the real total in the attribute `all_apps_minutes`. The most used app is picked among the sent apps, and is `none` when the filter left no app for today. Every sync sends the last seven days again, so changing the list changes those days on a receiver too: apps sent before disappear from days it already stored. The app says so next to the list.

## Test ping

**Send test** on an address's page and on the **Logs** tab, **Send Test Ping** in the setup, and every QR pairing (right after it is applied, to the paired address with the paired secret) send one small payload with no records in it:

```json
{
  "test": true,
  "message": "Test ping from Life Dashboard",
  "timestamp": "2026-10-04T12:00:00Z",
  "app_version": "1.32.0",
  "source": "health_connect",
  "writeback": { "answer": "body" }
}
```

`writeback.answer` (from 1.32.0) asks the Life Dashboard integration to put the signature of its answer in the body, as [every request of Receive](#the-signed-body) does; any other receiver can ignore it. When the address has a signing secret, the app checks the integration's answer to the ping the same way: the ping stands on a signature that matches, in the body or in the header, and an `in_reply_to` that names the ping, and fails on a signature that does not match, on an answer to another request, and on an unsigned answer that names `signed_body`. It does not look at `life_dashboard.writeback` or at the age of `issued_at`; those are for the answers Receive reads. A receiver that is not the integration is not checked, and its answer needs no signature. An integration before 1.3.0 behind Home Assistant Cloud still passes, and the **Receive** page then asks to update it.

`source` is the section the address belongs to, `health_connect` or `screen_time`, so a receiver can tell which of its last-sync times the ping answers for (the iOS app sends `healthkit_ios`). It is signed like any other request. A ping is retried like a sync but never queued in the outbox, and the pairing stays in place when it fails: the app names the reason. [Pairing your own receiver](pairing.md#after-pair-the-test-ping) shows what a receiver that hands out its own QR code should answer.

## Advanced semantics

### Daily totals

When several apps write the same activity to Health Connect (phone and watch, or a mirroring app such as Health Sync), the raw records contain each copy and adding them up double-counts. The payload therefore also carries `daily_totals`, computed with Health Connect's aggregate API, which deduplicates across sources and matches what the Health Connect app shows.

```json
"daily_totals": [
  { "date": "2026-10-03", "steps": 9874, "distance_meters": 7120.0, "active_calories": 498.4, "total_calories": 2390.1, "floors_climbed": 14, "elevation_gained_meters": 131.4 },
  { "date": "2026-10-04", "steps": 8421, "distance_meters": 6210.4, "active_calories": 412.0, "total_calories": 2231.5, "floors_climbed": 9, "elevation_gained_meters": 86.0 }
]
```

- A sync carries today and the two days before, each the phone's local day from midnight to midnight. Today's entry is a running total up to the moment of the sync; replace the stored day with each newer figure, newer meaning a higher `sequence` (see [Outbox and sequence](#outbox-and-sequence)).
- Only enabled types appear: `steps`, `distance_meters` (meters), `active_calories` and `total_calories` (kcal), `floors_climbed`, `elevation_gained_meters` (meters) and `wheelchair_pushes`. A day without any of them is left out.
- Every payload of one sync carries the same `daily_totals`. Deletion payloads and heartbeats carry none.
- A backfill carries a total for every day its window touches, in every payload of the window, so a receiver that keeps history gets the real total for each past day. A day cut by a window boundary appears in both windows with the same figures.
- **Daily totals in payload** under **More > Advanced** on the **Health** tab switches them off.

Health Connect counts every stretch of time once. Where records of different apps overlap, the app highest in Health Connect's priority list for that category counts. Where records of one app overlap, the one written last counts. Records that do not overlap all count, so a copy that a source writes into the wrong minute is in the total too (see [DATA_SOURCES.md](DATA_SOURCES.md#gadgetbridge-nodomainfreeyourgadgetgadgetbridge)). An app that is not in that priority list does not count at all; Health Connect normally adds an app there when it is allowed to write.

Use `daily_totals` for the totals per day and the raw records for detail. They are not measurements of a single exercise session: a day can include other activities and other sources. Records that arrive late, for example a watch that uploads hours later with the original timestamps, are still delivered: the sync filters on each record's modification time, not on its timestamp.

### Data resolution

A chest strap writes a heart rate sample every second, which is 86,400 records a day that no dashboard reads one by one. Any of the bucketable types can be sent as one value per time window instead: 1, 5 or 15 minutes, or hourly, set per type under **What to send > Data resolution** on the **Health** tab. Everything defaults to every record.

A bucketed series replaces its raw array under the same key, and the objects inside have a different shape. They never carry the raw field name, so `"bucket_start" in obj` is a reliable test and a parser looking for `bpm` cannot mistake an average for a measurement.

```json
"heart_rate": [
  { "bucket_start": "2026-10-04T08:00:00Z", "bucket_end": "2026-10-04T08:01:00Z",
    "sample_count": 58, "avg": 72.4, "min": 66.0, "max": 81.0, "sources": ["com.garmin.android.apps.connectmobile"] }
],
"steps": [
  { "bucket_start": "2026-10-04T08:00:00Z", "bucket_end": "2026-10-04T09:00:00Z",
    "sample_count": 12, "total": 1840.0, "complete": true }
],
"_resolutions": { "heart_rate": "1m", "steps": "1h" }
```

Measured values (heart rate, speed, power, cycling and step cadence, heart rate variability, oxygen saturation, respiratory rate, skin temperature) are averaged into `avg`, with `min` and `max` kept, because an average alone cannot tell a night's sleep from a sprint. Accumulated quantities (steps, distance, active and total calories, floors climbed, elevation gained, wheelchair pushes) are summed into `total` and carry no average. `avg`, `min`, `max` and `total` are numbers with a decimal point, even for steps. `sources` lists the apps whose records went in, and is left out when there are none. `_resolutions` names the window per bucketed series (`1m`, `5m`, `15m` or `1h`), so a receiver can store the data correctly without being configured separately.

When you store buckets:

- **Windows are aligned to the clock**, not to the first sample. A 15-minute window starts at :00, :15, :30 or :45 in UTC, so buckets from different syncs line up.
- **`sample_count` says how complete a bucket is.** A window with two samples and one with sixty are both one object; without the count you cannot tell them apart or merge them.
- **A window is normally sent once, complete.** Bucketed series arrive in the last payload of a sync, even when a large backlog made the sync deliver its raw records in several payloads. A window that is still filling when a sync runs is not sent yet; its samples are kept and bucketed together with the next sync's records, so the bucket goes out whole.
- **Empty windows produce nothing.** No bucket means nothing was measured, which is not the same as a measured zero.

A window can still go out again: a record arrives late for a window already sent (a watch uploading hours after the fact), a record is edited, or a source writes records again that it wrote before. Some sources export their last hour again on every sync under the same record IDs, which Health Connect stores as new versions of the same records. So a receiver keys on the series and `bucket_start`, and what it does with a bucket for a window it already holds depends on one field:

- **`"complete": true`: replace the stored window.** The bucket holds every record Health Connect had in the window when it was built, not only the ones that changed. Adding it to the stored one would count a rewritten record twice. Only accumulated series carry it.
- **No `complete`: combine.** The bucket holds only the samples that changed: add the `sample_count`s, add the `total`s, take the smaller `min` and the larger `max`, and weight the `avg` by `sample_count` (`(avg1 * n1 + avg2 * n2) / (n1 + n2)`). Measured series always go out this way: a sample that comes again because its source wrote it again leaves the window's `avg`, `min` and `max` as they were and only raises `sample_count`. An accumulated series goes out this way when the app could not read the whole window: a window reaching back past the range the sync read, or a read that had to skip part of its range.

In a backfill, an accumulated series is read from bucket bound to bucket bound rather than from the 3-day window's own bounds, so the windows' read ranges meet at bucket bounds, and every bucket is read by exactly one backfill window and goes out once, complete. The bucket that contains the moment the backfill started is left to the normal sync.

Bucketing applies to webhook payloads only. The Home Assistant sensors always publish the latest value or today's total, and `daily_totals` is unaffected because it comes from Health Connect's own aggregate. Buckets carry no `metadata`.

### Deletions

A record that is deleted in Health Connect leaves nothing behind for a sync to read, so a receiver that stores records would keep it forever. Apps that edit by replacing make this visible: Cronometer, for instance, deletes a meal and inserts a new one, which arrives as a second record with a different `uuid` while the original is still on the receiver.

The app follows Health Connect's change feed and names the records that are gone:

```json
"deleted_records": [
  { "type": "nutrition", "uuid": "abde87cd-1097-47ca-a262-0fdfe0a0b795" }
]
```

- `type` is the payload key the record arrived under, so a receiver drops that `uuid` from that collection.
- A heart rate, speed, power, cadence or skin temperature deletion names the record, while its samples arrived as `<record uuid>#<epoch millis>`: drop every sample whose `uuid` starts with that `uuid` followed by `#`.
- The field is absent when nothing was deleted. Deletions ride along on the first payload of a sync, and when nothing else changed they get a [deletion payload](#payload-overview) of their own.
- The app never names a record as deleted that exists again, and never sends one `uuid` as a record and as a deletion in the same payload.

A `uuid` in `deleted_records` means the record was gone when the app read the change feed, not that the ID is retired. Some sources revise a record by deleting it and writing it again under their own client record ID, as Fitbit does with sleep and calories. The new record gets the same `uuid`, so a deleted `uuid` can arrive again later as a record. Store it again.

Two limits to build around:

- **Tracking starts when the app first syncs a type**, so deletions from before that were never observable.
- **Some syncs cannot vouch for a type.** Those are named in `deletions_unavailable`, a list of payload keys. It happens when Health Connect has forgotten the type's change feed after 30 days without a read, when a type has more changes than one sync can read, when a type cannot be read at all, and when Health Connect does not answer within the time the sync allows the deletion step (five seconds per type, twenty in total). In the last case the type keeps its place in the change feed and is read on the next sync. In each case the app does not know what was deleted, so reconcile those types against a [backfill window](#backfill-windows) instead of trusting the incremental payload.

```json
"deletions_unavailable": ["hydration", "nutrition"]
```

### Records outside the read window

Each sync reads a type starting a week before the last sync that read the whole type (30 days back at most), and keeps only what changed since that sync. The same change feed shows records that a source wrote or edited long after their own timestamp: a watch that was away from the phone for more than a week uploads its readings with their original times. Those that fall before the read range are not in the payload. They are named per payload key in `records_outside_window`:

```json
"records_outside_window": {
  "heart_rate": { "count": 412, "from": "2026-09-14T06:02:11Z", "until": "2026-09-20T12:00:03.114Z" }
}
```

`count` is how many such changes Health Connect reported, `from` the timestamp of the oldest of them, and `until` where the range the sync read started (`read_from` in [`_diagnostics`](#diagnostics)), not the time of the newest record. A [backfill](#backfill-windows) of `from` to `until` sends them. Like deletions, the field is absent when there are none and rides along on the next payload that goes out, or on one of its own.

### Backfill windows

**Send history** under **What to send** on the **Health** tab sends past data in 3-day windows, oldest first: a length from 30 days to 5 years, or all history from the oldest record of the enabled types. A backfill is also the fallback for deletions, and marks each window it has sent in full. Every backfill payload carries:

```json
"backfill": true,
"window_start": "2026-09-01T07:15:02Z",
"window_end": "2026-09-04T07:15:02Z",
"window_complete": true
```

Windows are 72 hours long. The first starts the chosen length before the moment the backfill started, so the bounds fall at that time of day, not at midnight; for all history it starts at the time of the oldest record. The last window ends at that moment, and can be shorter than the others.

- `window_complete: true` is on the last payload of a window. It means every record the phone holds for that window has now been sent, so a receiver may treat any `uuid` it holds for that window, but that the backfill did not send, as deleted.
- A window split into several payloads carries `window_complete: false` on all but the last.
- A window can also end on `false` with nothing after it. When a type could not be read, or the window needed more than 400 payloads, the backfill stops there with an error. Run it again and it sends that window again from its first payload. Never drop records on `false`.
- A window that holds nothing still sends one payload with `window_complete: true`, which is what distinguishes an empty window from an unreported one.
- Backfill payloads carry `sequence` and `daily_totals` like sync payloads, and never `writeback`. A backfill does not touch what the regular sync keeps track of.

### Outbox and sequence

A payload that failed is kept in an outbox on the phone and sent again, oldest first, at the start of the next sync, with the settings the app has by then. The drain stops at the first payload that fails again, so the order holds while a receiver is down or misconfigured. A payload refused with 400, 413 or 422 is skipped instead (see [Responses, retries and timeouts](#responses-retries-and-timeouts)), so the payloads queued after it may arrive before it.

The outbox holds up to 700 Health Connect payloads, a week of 15-minute syncs; beyond that the oldest is dropped, with a log row and a notification. Screen Time keeps only its newest failed week, which replaces the one queued before it, so expect gaps in its `sequence`; after more than a week without a delivery, days that fall out of that week are lost, again with a log row and a notification. One sync drains for at most 2 minutes and leaves the rest to the next.

Every Health Connect and Screen Time payload carries `sequence`, from one counter per install that only goes up. It is taken when the payload is built and kept while the payload waits in the outbox, so a retry carries the number it was built with. Payloads normally arrive in order, but one refused with 400, 413 or 422 and offered again later, or one that waited in the outbox, can arrive after a newer one, and so can any payload behind several webhook URLs, a proxy or a retrying load balancer. Such a payload still holds records that no later payload repeats, so do not ignore it as a whole: apply its records, deduplicated on `uuid`, and use `sequence` to settle the rest. A record from a payload with a lower number than the one that named it in `deleted_records` stays deleted, and `daily_totals` for a date come from the payload with the highest number that carried that date. Keep the numbers per install and `source`: the two sources share the counter, so per source the numbers only go up but can skip. Screen Time works the same way per date, see [Screen Time payload](#screen-time-payload). The iOS app sends `sequence` as well, from its own counter per install; payloads from iOS 1.5.0 and older have none, so treat a missing one as unknown rather than zero.

Redirects are followed only on the same host: the same port, or `http` on port 80 moving up to `https` on 443, at most 5 in a row. The log notes the new address so you can enter it and skip the extra request. A redirect to another host, from `https` down to `http`, or to plain `http` without **Allow plain HTTP webhooks** is not followed: it would send the body, the signature and your custom headers to an address you did not enter. The log names the host it pointed at.

#### Google Apps Script

A Google Apps Script web app (`https://script.google.com/macros/s/.../exec`) is the one exception. Apps Script runs `doPost` on the POST itself and then answers `302` with the script's output parked on `script.googleusercontent.com`. By then the payload has arrived, so the app counts it as delivered and reads that answer with a plain `GET`, without the body, the signature or your custom headers. The POST is never repeated for it, because that would run the script twice; an answer that cannot be read is noted in the log and does not undo the delivery. Only a `301`, `302` or `303` from a `/macros/` path on `script.google.com` to a `/macros/` path on `script.googleusercontent.com`, both over `https` on port 443, counts.

Deploy the script as a web app with **Execute as** set to yourself and **Who has access** set to **Anyone**. With any other access Google sends the POST to its sign-in page, nothing reaches the script, and the log says so. Apps Script cannot read request headers, so it cannot check `X-Signature` or a custom header. Put a long random token in the URL instead (`.../exec?token=...`) and have the script compare `e.parameter.token` before it writes anything; the app sends the URL exactly as you entered it. Anywhere else the app refuses an address with a credential in it (`user:pass@`, or a `password`, `token`, `access_token`, `apikey`, `api_key`, `secret` or `auth` parameter), since addresses are stored as plain text and show up in backups and the logs; a header carries those instead. An Apps Script URL, also a Google Workspace one (`/a/macros/<domain>/s/.../exec`), keeps its query because a header is no option there. The script's answer is not read back as a write-back response.

### Record metadata

With **Record metadata in payload** on (**Health** tab, **More > Advanced**; off by default), every record carries Health Connect's metadata for it under `metadata`:

```json
"sleep": [
  { "session_end_time": "2026-10-04T06:12:00Z", "duration_seconds": 30120, "stages": [],
    "uuid": "75efaf66-a70d-4f27-b6a8-ef6d529d4cbf", "source": "com.fitbit.FitbitMobile",
    "metadata": {
      "last_modified": "2026-10-04T08:41:17.203Z",
      "client_record_id": "sleep-2026-10-03",
      "client_record_version": 4,
      "recording_method": "automatic",
      "device": { "manufacturer": "Google", "model": "Pixel Watch 3", "type": "watch" },
      "start_zone_offset": "+02:00",
      "end_zone_offset": "+02:00"
    } }
]
```

- `last_modified` is when the source last wrote the record. A band that keeps revising a night after waking moves it with every revision, so a receiver can tell an intermediate duration from the settled one, and keep the copy with the newest `last_modified` when two arrive out of order.
- `client_record_id` and `client_record_version` are the writing app's own ID and version for the record, when it gave them. A source that writes a record again under the same ID raises the version.
- `recording_method` is `active` (a workout the user started), `automatic` (recorded in the background), `manual` (typed in) or `unknown`.
- `device` is the device the source says it recorded on; `type` is one of `watch`, `phone`, `scale`, `ring`, `head_mounted`, `fitness_band`, `chest_strap`, `smart_display` or `unknown`.
- `zone_offset` belongs to a record at one moment (a weight, a heart rate variability reading), `start_zone_offset` and `end_zone_offset` to a record over a period (steps, a night, a workout, and the heart rate, speed, power, cadence and skin temperature records whose samples are sent). They are the offsets the source wrote, such as `+02:00`, with `Z` for UTC. With them a receiver puts a record on the local day it happened on, even after traveling.

Anything Health Connect does not have is left out, so `metadata` holds at least `last_modified` and `recording_method`. Heart rate, speed, power, cadence and skin temperature samples carry the metadata of the record they belong to. Buckets carry none: a window has no single record. Records the app wrote itself through Receive never go out, with or without metadata. Metadata makes payloads larger, by roughly 150 to 250 bytes per record, which matters most for dense heart rate; [Data resolution](#data-resolution) is the way to keep those small.

### Diagnostics

A Health Connect payload with records, and the payload of an empty backfill window, ends with a `_diagnostics` object: one entry per type this payload read, keyed by payload key, so a receiver can see what Health Connect returned before and after the incremental filter. Screen Time payloads, test pings, heartbeats and deletion payloads have none. When one sync sends a backlog over several payloads, the payloads after the first read only the types still draining, so their `_diagnostics` has entries for those types only.

```json
"_diagnostics": {
  "heart_rate_variability": {
    "permission_granted": true,
    "page_count": 1,
    "raw_record_count": 472,
    "raw_min_time": "2026-09-11T22:10:00Z",
    "raw_max_time": "2026-09-12T05:20:00Z",
    "raw_latest_modified_time": "2026-09-12T05:43:39.120Z",
    "filtered_record_count": 0,
    "min_time": null,
    "max_time": null,
    "last_sync": "2026-09-12T05:44:06.439Z",
    "error": null,
    "own_records_skipped": 0,
    "read_from": "2026-09-05T05:29:02.112Z",
    "lookback_gap_from": null
  }
}
```

| Field | Meaning |
|---|---|
| `permission_granted` | Whether the app holds the read permission for the type |
| `page_count` | Pages Health Connect returned. 0 in a backfill payload whose records came from pages the backfill had read before |
| `raw_record_count` | Records Health Connect returned for the read range (samples, for heart rate, speed, power, the two cadences and skin temperature) |
| `raw_min_time`, `raw_max_time` | Timestamp range of those records |
| `raw_latest_modified_time` | Newest modification time among them |
| `filtered_record_count` | Records newer than the watermark, that is, delivered in this payload |
| `min_time`, `max_time` | Timestamp range of the delivered records |
| `last_sync` | The watermark this read filtered against |
| `error` | Why the type was not read, or read only in part; null otherwise |
| `own_records_skipped` | Records the app wrote itself through Receive, left out of the payload |
| `read_from` | Start of the read range |
| `lookback_gap_from` | Null unless a pause was too long for the read range, see below |

When `raw_latest_modified_time` is older than `last_sync`, the source app has not written anything new yet. `read_from` is a week before the last sync that read the whole type, so a phone that was off or asleep for a while still picks up what a watch wrote before the pause, reaching back 30 days at most. When a pause was longer than that, `lookback_gap_from` says from where: records timestamped between it and `read_from` that were written or edited during the pause were not read, and a backfill of that range sends them. A sync that sends nothing keeps the gap for the next payload, so it is named at least once.

`error` messages a receiver can act on:

- "Health Connect did not return ... within 10 s" and "skipped: the read step used its budget of 120 s": Health Connect did not answer in time. The type keeps its place and the next sync reads it.
- "skipped: Health Connect's read quota is used up": Health Connect refused a read because the quota, which it counts per call and per app, was used up. The sync stopped reading there and the next one continues from there.

See [DATA_SOURCES.md](DATA_SOURCES.md) for what individual source apps do and do not write.

<a id="inbound-what-the-integration-may-answer"></a>

### Inbound: what the integration may send back

The app can also take measurements the other way: readings from a scale or a blood pressure monitor in Home Assistant go into Health Connect, and from there to Samsung Health or Google Health. This is **Receive** on the **Health** tab, and it needs the [Life Dashboard integration](https://github.com/owen282000/life-dashboard-ha) 0.7.0 or later. There is no second channel: the measurements ride back in the integration's response to the POST the app already makes. A receiver that is not the integration is not affected in any way; nothing in its response is used.

#### What the app adds to its request

When Receive is on, the payload for one webhook URL, the source URL (the section's URL that contains `/api/webhook/` or is a Home Assistant Cloud webhook on `hooks.nabu.casa`; the app asks which when there are several), carries a `writeback` block. Every other URL of the section gets the plain payload, and the block never appears in Screen Time or backfill payloads; a [test ping](#test-ping) carries it with `answer` alone. Receive needs a signing secret on the source URL, and verifies the responses with that one.

```json
"writeback": {
  "protocol": 1,
  "types": ["weight", "body_fat", "blood_pressure"],
  "history": false,
  "answer": "body",
  "ack": ["sensor.bathroom_scale_weight@1790405400000"],
  "failed": [
    { "id": "sensor.bathroom_scale_body_fat@1790405400000", "code": "permission_denied" }
  ]
}
```

- `protocol` is always `1`.
- `types` are the types the user switched on and holds the Health Connect write permission for; the integration sends readings of those types only.
- `history` is `true` when **Accept older measurements** is on. It is informational: the app enforces the 30-day window itself.
- `answer` is always `"body"`, from 1.32.0: it asks for [the signed body](#the-signed-body). An integration before 1.3.0 ignores it and answers with the header alone.
- `ack` names the readings written since the previous request (inserted, or already present at the same or a higher version and therefore left alone).
- `failed` names the readings that were not written, each with a code from the table below, never with its value.

A sync that has nothing to send still makes one request to the source URL when Receive is on, a heartbeat: `timestamp`, `app_version`, `source` and the `writeback` block, no record arrays, no `daily_totals`, no `sequence`, no `_diagnostics`. It is signed like any other request and never queued in the outbox.

<a id="the-answer"></a>

#### The response

The integration responds to every accepted POST (status 200) with a JSON body and a signature over it:

```
X-Signature: sha256=<hex of HMAC-SHA256(k_resp, raw response body)>
k_resp = HMAC-SHA256(key = secret as UTF-8 bytes, message = "life-dashboard-response-v1" as UTF-8 bytes)
```

The response key is derived from the shared secret and is never the secret itself, so a request the app signed can never be played back to it as a response. The app checks, in this order, and stops at the first fault without writing anything:

1. The body is at most 262144 bytes.
2. A body that is [the signed body](#the-signed-body) has `life_dashboard_signed` equal to `1` and a `signature` equal (in constant time) to the app's own computation over the UTF-8 bytes of `answer`; only then is `answer` read. For any other body, the header is present and equal (in constant time) to the app's own computation over the raw body.
3. `life_dashboard.writeback` is `1`.
4. `writeback.in_reply_to` equals the `X-Signature` the app put on this very request.
5. `writeback.issued_at` is within 10 minutes of the phone's clock.
6. There are at most 200 readings.

<a id="the-signed-body"></a>

Some routes do not pass the header on. Home Assistant Cloud hands the phone the status, the body and the Content-Type of an answer and nothing else, so through a cloud webhook `X-Signature` never arrives. The app therefore asks, with `"answer": "body"` in every `writeback` block, for the signature inside the body, and the integration (1.3.0 or later) then answers:

```json
{
  "life_dashboard_signed": 1,
  "answer": "{\"life_dashboard\":{\"version\":\"1.3.0\",\"writeback\":1,\"signed_body\":1},\"writeback\":{...}}",
  "signature": "sha256=<hex of HMAC-SHA256(k_resp, UTF-8 bytes of answer)>"
}
```

`answer` is the response described here, as text, byte for byte, and `signature` is what the header would have carried over it, under the same key. The app checks the signature over that text as it stands and only then reads it as JSON, so a hop that rebuilds the outer JSON cannot break it. For a signed body the signature inside decides: the header is not looked at. There is no unsigned form: a signed body without `signature`, or with any other value of `life_dashboard_signed`, is rejected.

Every answer of an integration that can do this names `"signed_body": 1` in `life_dashboard`. An answer with the protocol block, without that field and without a signature that arrived is an integration before 1.3.0 behind such a route: nothing in it is read, the **Receive** page asks to update the integration to 1.3.0, and it is not counted as a failed round. On a route that keeps the header, an integration before 1.3.0 works as it always did.

A rejected response is one row in the **Logs** tab. A response without the protocol block at all, which is what an integration older than 0.7.0 sends, makes the **Receive** page ask to update the Life Dashboard integration, or to check that this webhook is the integration's; an app with Receive off takes no measurements from the body.

```json
{
  "life_dashboard": { "version": "0.7.0", "writeback": 1 },
  "writeback": {
    "in_reply_to": "sha256=9f2c41d8...",
    "issued_at": "2026-09-27T06:35:01Z",
    "configured": ["weight", "body_fat", "blood_pressure", "height"],
    "pending": [
      {
        "id": "sensor.bathroom_scale_weight@1790490600000",
        "version": 1,
        "type": "weight",
        "kilograms": 81.35,
        "time": "2026-09-27T06:30:00Z",
        "zone_offset": "+02:00",
        "recording_method": "auto",
        "device": { "type": "scale", "manufacturer": "Xiaomi", "model": "Mi Body Composition Scale 2" }
      },
      {
        "id": "sensor.omron_systolic@1790490720000",
        "version": 1,
        "type": "blood_pressure",
        "systolic": 128.0,
        "diastolic": 82.0,
        "time": "2026-09-27T06:32:00Z",
        "zone_offset": "+02:00",
        "recording_method": "active",
        "body_position": "sitting_down",
        "measurement_location": "left_upper_arm",
        "device": { "type": "unknown", "manufacturer": "Omron", "model": "M7 Intelli IT" }
      }
    ],
    "more": false
  }
}
```

`configured` lists the types the integration has a mapping for, so the app offers a switch for exactly those. `pending` holds at most 200 readings, oldest first, and only of the types the request asked for; `more: true` says there are more waiting, and the app asks again in the same sync (in heartbeat form, at most five times) or on the next one. `pending` and `more` are absent when the request carried no `writeback.types`.

#### A reading

| Field | Required | Content |
|---|---|---|
| `id` | yes | `{entity_id}@{measured_at_ms}`; becomes the Health Connect `clientRecordId` |
| `version` | yes | integer from 1; becomes `clientRecordVersion`. A correction of the same measurement is the same `id` with `version + 1` |
| `type` | yes | one of the types below |
| type fields | yes | the field names of the outbound payload, in the units Health Connect wants |
| `time` | yes | the measurement time in UTC with `Z`, never the sync time |
| `zone_offset` | no | `"+02:00"`; absent means the phone's zone |
| `recording_method` | no | `auto` (default; `automatic` means the same), `active` or `manual` |
| `device` | no | `{"type", "manufacturer", "model"}`; `type` is one of `unknown`, `watch`, `phone`, `scale`, `ring`, `head_mounted`, `fitness_band`, `chest_strap`, `smart_display`, anything else counts as `unknown` |
| `time_source` | no | `"state"` when the integration used the entity's last change for lack of a timestamp entity; informational, it goes to the app's log |

`recording_method` is spelled differently in each direction: the integration sends `auto`, while the outbound [record metadata](#record-metadata) says `automatic` for the same thing. The app reads both as a reading recorded in the background, so an outbound value can be copied into an inbound reading. Any other value it does not know is read as `auto` too.

| `type` | Fields | Health Connect record |
|---|---|---|
| `weight` | `kilograms` | WeightRecord |
| `height` | `meters` | HeightRecord |
| `body_fat` | `percentage` | BodyFatRecord |
| `lean_body_mass` | `kilograms` | LeanBodyMassRecord |
| `bone_mass` | `kilograms` | BoneMassRecord |
| `body_water_mass` | `kilograms` | BodyWaterMassRecord |
| `blood_pressure` | `systolic`, `diastolic`, optional `body_position` (`unknown`, `standing_up`, `sitting_down`, `lying_down`, `reclining`) and `measurement_location` (`unknown`, `left_wrist`, `right_wrist`, `left_upper_arm`, `right_upper_arm`) | BloodPressureRecord |

Unknown fields in a reading are ignored; an unknown `type` is reported as `unsupported_type`. BMI, muscle mass and visceral fat have no Health Connect record and are not offered.

#### What the app checks before it writes

Every reading is validated on the phone, and a reading that fails is reported back under `failed` with one of these codes:

| Code | Meaning | What the integration does |
|---|---|---|
| `permission_denied` | the write permission for this type is missing or was revoked | drops it and raises a repair issue asking for the permission |
| `unsupported_type` | a type this app version does not know | drops it and asks to update the app |
| `out_of_range` | outside the bounds below | drops it and warns in the Home Assistant log, naming the entity and not the value |
| `too_old` | older than 30 days while `history` is off | drops it and warns; the **Send history to phone** button explains the switch |
| `invalid` | a field missing or not a number, or a time more than 5 minutes in the future | drops it and warns |
| `rate_limited` | Health Connect's quota | keeps it and offers it again on the next request |
| `hc_unavailable` | Health Connect did not answer in time, or answered with an error | keeps it and offers it again on the next request |

Bounds, inclusive: weight 1 to 500 kg; height 0.3 to 2.8 m; body fat 1 to 80 %; lean body mass 1 to 300 kg; bone mass 0.1 to 30 kg; body water mass 1 to 300 kg; systolic 30 to 300 mmHg; diastolic 10 to 250 mmHg and below systolic. Exactly zero is always out of range.

#### Idempotence

The `id` becomes the record's `clientRecordId` and the `version` its `clientRecordVersion`, which Health Connect scopes to the writing app. Sending the same reading again is therefore harmless (the app acknowledges it without a write once it knows the ID at that version, and Health Connect ignores an equal or lower version anyway), and a correction with a higher version replaces the earlier record. The app cannot touch records other apps wrote. Records the app writes carry the app's own package as `source`, and the app leaves them out of its outgoing payloads and out of `deleted_records`, so what came from Home Assistant never goes back to it; `_diagnostics` counts them per type as `own_records_skipped`.

Three edge cases an integration should expect:

- **A lost reply from Health Connect.** When the insert succeeds but the confirmation arrives after the app's time budget, the records are in Health Connect while the app reports `hc_unavailable` and offers them again on the next request; the repeat is the same ID at the same version and changes nothing. Until that repeat, the app does not yet know those records as its own, so a deletion of one of them in between would appear in `deleted_records` with a uuid the integration never handed out; ignore uuids you do not know.
- **A forgotten ledger.** The app remembers the last 5000 readings it wrote, and forgets all of them when the source URL or the secret changes. A record beyond that is still the app's own in Health Connect (it never goes back out as a record), but a later deletion of it can appear in `deleted_records` for the same reason as above.
- **Blood pressure above 200 mmHg.** The bounds the app checks (30 to 300 systolic, 10 to 250 diastolic) are wider than Health Connect's own constructor limits (20 to 200 systolic, 10 to 180 diastolic). A reading in between passes the app's validation, Health Connect then refuses it, and the app reports `out_of_range` for that reading alone. Do not test the upper bounds with values above 200 and 180.

## Older app versions

A receiver that only talks to the current app can skip this section. Payloads that waited in an outbox, or phones that were not updated, can still come from older versions; `app_version` says which. [CHANGELOG.md](../CHANGELOG.md) has the full history.

| Versions | Difference |
|---|---|
| Before 1.14.0 | No bucketed series and no `_resolutions` |
| Before 1.17.0 | Backfill payloads carry no `daily_totals`; in 1.17.0 only the first payload of each window does |
| Before 1.18.0 | No `deleted_records`, `deletions_unavailable`, `sequence` or `window_complete` |
| 1.18.0 through 1.21.0 | Could name a record in `deleted_records` that exists again, and send one `uuid` as a record and as a deletion in the same payload. For these payloads, apply `deleted_records` before the records of the same payload, and let a record that arrives in a later payload restore a `uuid` that was deleted. |
| Before 1.20.0 | No `writeback` and no `own_records_skipped` |
| Before 1.32.0 | No `writeback.answer`, test pings carry no `writeback`, and a response is only accepted with the `X-Signature` header |
| Before 1.21.0 | No `records_outside_window`, `read_from` or `lookback_gap_from`; Screen Time payloads carry no `sequence` |
| Before 1.22.0 | Test pings carry no `app_version` |
| Before 1.23.0 | No `metadata`, `app_filter` or `filtered_screen_time_minutes`, and no bucket carries `complete`. A window they sent again holds only the late records, so combine it with the stored window as described under [Data resolution](#data-resolution); a record they read again because its source wrote it again is counted twice by that rule, and nothing in the payload tells that case apart. In a backfill, the window that straddled each 3-day chunk bound went out with only its part after the bound, and a measured series with a backlog could lose the samples of the window its chunk ended in. |
| 1.23.0 through 1.25.0 | Nutrition records carry no `metadata`, also with **Record metadata in payload** on |
| Before 1.35.0 | Screen Time days carry no `slot_minutes` or `slots` |
| Before 1.26.0 | Exercise sessions carry no `segments` or `laps`, also when the recording app wrote them |
| Before 1.27.0 | No `timezone`, and exercise sessions carry no `name` or `title` |
| Before 1.36.0 | Exercise sessions carry no `kcal` or `meters` |

<a id="home-assistant-webhook"></a>

## Home Assistant and other backends

The [Life Dashboard integration](https://github.com/owen282000/life-dashboard-ha) is a receiver for Home Assistant that pairs by QR code and keeps the history in long-term statistics. Home Assistant's own webhook trigger can also take the payload into an automation. For n8n and Node-RED, see [n8n and Node-RED](#n8n-and-node-red). For sensors without any server-side wiring, use the built-in MQTT publishing with Home Assistant Discovery instead; see [features.md](features.md#home-assistant-and-mqtt).

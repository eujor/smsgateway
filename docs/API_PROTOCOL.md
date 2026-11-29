# EUJOR SMS & USSD Gateway Protocol v2

This language-neutral contract connects the Android SIM agent to any self-hosted receiver server (PHP, Go, Python, Node.js, Java, etc.).

## Roles and URL ownership

There are two separate programs:

- **Android app:** installed on the phone. It is an HTTP client and SIM agent. It makes outbound HTTPS requests; it does not host an HTTP server, so there is no Android-side URL for the receiver to call.
- **Receiver / SMS server:** installed on your hosting server. It hosts the device API routes below, authenticates the Android app, queues SMS/USSD jobs, and stores the app's result callbacks.

The Android app appends these paths to the **Receiver base URL** saved in Settings:

| Method and path | Called by the Android app when | Receiver server must |
|---|---|---|
| `GET /api/v1/agent/health` | The user taps **Test receiver server** on the Home page | Authenticate the device and return the health response. |
| `GET /api/v1/agent/jobs/next?device_id=<UUID>&wait_seconds=3&limit=20` | The agent is connected; this request is repeated continuously | Hold the long-poll for up to 3 seconds, return a job immediately when available, or HTTP 204 when the wait expires. |
| `POST /api/v1/agent/results` | The Android app has an SMS/USSD event to report | Durably store the event, then return the exact acknowledgement described in section 12. |

**Heartbeat is not part of the base-URL route list.** It is an optional POST to a separate complete HTTPS URL entered in Settings. The app uses that URL exactly as entered and does not append a path.

The receiver server may expose another API, such as `POST /api/v1/requests`, for third-party applications to submit work. That API belongs to the receiver server and is called by those applications, not by the Android app. See section 3.

## Illustrative deployment URLs — not dependencies

These EUJOR URLs are examples showing how a receiver backend and a request-producing application can be deployed. They are **not required services**, are not hardcoded into the Android app, and are not a restriction on which systems may be used.

| Illustrative URL | Role |
|---|---|
| [https://vps.eujor.tech/bundle.php](https://vps.eujor.tech/bundle.php) | Example SMS server / receiver API. It represents the server-side API that authenticates devices, maintains the durable job queue, supplies jobs to Android and receives/acknowledges result events. |
| [https://vps.eujor.tech/bingwa/sokoni](https://vps.eujor.tech/bingwa/sokoni) | Example third-party request-producing system. It represents a client application that submits actions such as USSD requests, OTP SMS, billing/payment operations or Bingwa/Sokoni-style workflows to a receiver API. |

The Android app does not depend on either domain and does not call the Sokoni web page. The receiver base URL is supplied by the user in Android Settings. These illustrative services can be replaced, changed or taken offline at any time. An installation using its own compatible receiver and its own request-producing system continues to work independently of these examples.

You may implement both sides yourself using PHP, Go, Python, Node.js, Java or another server technology:

- Your **receiver/SMS server** owns the API endpoints, authentication, durable queue, polling response, result storage and acknowledgement.
- Your **request-producing system** can be any authorised third-party application, billing platform, OTP service, USSD portal, business application or website. In the current EUJOR implementation it authenticates to protected request endpoints using the same Device ID and device API key pair saved through Sokoni.
- The Android app is the device-side SIM agent. It only needs the compatible receiver base URL, the device API key and the device UUID.

### Minimum queue and endpoint architecture

The required architecture is a queue-backed hand-off. The Android app does not call the requester's web page and does not fetch work from an arbitrary queue URL. It polls the receiver's defined jobs endpoint. Therefore, your application-facing enqueue endpoint and the Android-facing polling endpoint must read/write the **same persistent queue**.

A typical flow is:

```text
Your billing / OTP / USSD / business application
              |
              | 1. Submit request to your own enqueue endpoint
              v
Your receiver / SMS server
              |
              | 2. Validate, authorise and durably store a job
              v
        Persistent job queue
              ^
              | 3. Android long-polls and claims eligible jobs
              |
        EUJOR Android app
              |
              | 4. Executes SMS / USSD using the selected SIM
              | 5. POSTs result event to receiver
              v
Your receiver / SMS server
              |
              | 6. Store event, then acknowledge event_id
              v
Your application (status lookup or your own secured webhook)
```

The route `POST /api/v1/requests` shown in section 3 is an **example application-facing enqueue route**. It is implemented by your receiver for your applications; it is not a fixed endpoint called by Android. You may use another path or request format for your own applications, provided your receiver validates the request and writes a compatible job to the same queue that the Android polling endpoint reads.

The Android-facing routes that the app expects are:

| Method and path (relative to the configured receiver base URL) | Responsibility |
|---|---|
| `GET /api/v1/agent/health` | Receiver returns a successful health response when the user tests the connection. |
| `GET /api/v1/agent/jobs/next?device_id=<UUID>&wait_seconds=3&limit=20` | Receiver long-polls the durable queue and returns only jobs authorised for the authenticated device. Return HTTP 200 with a `job` object or `jobs` array (up to 20), or HTTP 204 when no job is available before the wait expires. |
| `POST /api/v1/agent/results` | Receiver accepts the app's progress/final event, stores it durably and returns the exact HTTP 200 JSON acknowledgement in section 12. |

Other routes—application request creation, request status, continuation/cancellation, payment callbacks and any receiver-to-application webhook—belong to your own receiver/application design. They are not extra URLs that the Android app calls unless explicitly listed as an Android-facing route above. The heartbeat is also user-configured as a separate complete HTTPS URL; there is no fixed heartbeat path.

At minimum, a compatible queue record needs unique `job_id` and `request_id` values, the target `device_id`, `type`, `action` and the operation-specific fields. For SMS this includes the recipient and message. For USSD it includes the dial code and optional array of input strings; continuation/cancel jobs carry the active session information. See sections 3, 7–11 for exact examples and validation.

A reliable receiver should commit the queue record before returning an accepted response to the requesting system, atomically lease/claim jobs so simultaneous polls cannot hand the same pending job to multiple devices, expire stale jobs, and make retries/idempotency explicit. It should retain result events independently of diagnostic logs and avoid blindly replaying SMS/USSD actions that may already have reached the SIM.

### Independence and security requirements

The current EUJOR receiver uses one paired credential set for its protected routes: `Authorization: Bearer <DEVICE_API_KEY>` and `X-Device-ID: <DEVICE_UUID>`. The server validates both against the pair saved through Sokoni. Bind each job to the authenticated Device ID. Use HTTPS, validate each operation and SIM slot, rate-limit requests, and do not let untrusted clients choose arbitrary callback URLs. If your receiver notifies the requesting system after a result, use a pre-registered authenticated callback or a status endpoint that you control.

## 1. Two separate trust relationships

A compatible backend has two independent API surfaces:

1. **Request-producing client → receiver server.** The client authenticates using the Device ID and device API key pair saved through Sokoni.
2. **Android agent → receiver server.** The phone uses that same paired Device ID and device API key.

The current EUJOR receiver does not define a separate application API key. Every protected request must carry both paired device credentials. Protect the device key and do not expose it in public pages, URLs, logs or client-side source.

## 2. Transport and device identity

### Required authentication for the current EUJOR receiver

Every protected endpoint requires both headers:

```http
Authorization: Bearer <DEVICE_API_KEY>
X-Device-ID: <DEVICE_UUID>
Accept: application/json
```

For POST requests, also send `Content-Type: application/json`. The API key is a header value, not a JSON field or query parameter.

The Android app generates the Device ID and device API key. The operator copies the exact pair into the Sokoni website's device-pairing configuration. The receiver stores the Device ID and a SHA-256 hash of the API key in private server-side storage; it does not need the plaintext key. The Android app does not register or upload its credentials automatically. If the key or Device ID is regenerated, update the saved Sokoni pairing before reconnecting.

**The current EUJOR receiver does not use a separate `APPLICATION_API_KEY`.** The request creation, status, continuation and cancellation routes also require the same paired Device ID and device API key. This remains true when the caller is a browser, Sokoni page or third-party request-producing client. Do not omit authentication headers from application-facing examples.

For `GET /api/v1/agent/jobs/next`, an exact pair match allows polling. If exactly one supplied credential matches the saved pair, the receiver returns HTTP 401 with `credential_mismatch: true`. If neither matches, it returns HTTP 204 with an empty body and no job. HTTP 204 in this case is not proof of successful authentication.


- HTTPS only, with normal TLS certificate and hostname validation.
- UTF-8 JSON using `application/json`.
- Every device has a unique per-device bearer API key and an app-generated UUIDv7 (time-ordered UUID). Existing device IDs remain unchanged when upgrading. Receiver-generated `job_id` and `request_id` values SHOULD also use UUIDv7 rather than auto-incrementing integers; the Android agent preserves the server-supplied IDs exactly. Callback `event_id` values are generated as UUIDv7. The Android app can generate a cryptographically random 256-bit key locally; configure that exact key and the device UUID in the receiver server before connecting. The Android app does not send a device-registration request. A server may alternatively issue a key for the user to paste into the app.
- Do not use IMEI or IMSI as device identity.
- Authenticated device requests include:
  - `Authorization: Bearer <DEVICE_API_KEY>`
  - `X-Device-ID: <DEVICE_UUID>`
  - `Accept: application/json`
- Bind each key to one configured device and its allowed capabilities. Support key rotation and revocation.

## 3. Requesting application API (receiver server endpoint)

This API is implemented and hosted by the **receiver server** for authorised request-producing clients. It is not called by the Android app. In the current EUJOR receiver, it requires the same Device ID and device API key pair saved through Sokoni; there is no separate application API key.

### Submit an SMS request

`POST /api/v1/requests`

Headers:
```http
Authorization: Bearer <DEVICE_API_KEY>
X-Device-ID: <DEVICE_UUID>
Accept: application/json
Content-Type: application/json
Idempotency-Key: order-9001-payment-receipt
```

Body:
```json
{
  "request_id": "example-request-9001",
  "device_id": "9d6c8e7a-3b42-4f31-a2c9-8b7f12345678",
  "type": "sms",
  "action": "send",
  "sim_slot": 1,
  "to": "254712345678",
  "message": "Your payment has been received."
}
```

### Submit a USSD request with a preloaded input chain

Use the same authenticated JSON POST headers shown for the SMS request above.


`POST /api/v1/requests`

```json
{
  "request_id": "balance-check-1001",
  "device_id": "9d6c8e7a-3b42-4f31-a2c9-8b7f12345678",
  "type": "ussd",
  "action": "execute",
  "sim_slot": 1,
  "code": "*188#",
  "tracking_id": "ussd-019acb20-7b90-7a21-a7a0-0a1b2c3d4e5f",
  "inputs": ["2"]
}
```

The phone enters each string only when a subsequent USSD prompt appears, with a minimum 2-second delay between inputs. Do not concatenate all inputs into a single USSD command. Every server-triggered USSD job must include a unique tracking_id; continuation and cancel jobs must repeat the same tracking_id.

### Server-driven interactive USSD

The continuation endpoint is protected by the same paired headers. Send `Authorization: Bearer <DEVICE_API_KEY>`, `X-Device-ID: <DEVICE_UUID>`, `Accept: application/json` and `Content-Type: application/json`.


The receiver server should expose a continuation route for the requesting application, for example:

`POST /api/v1/requests/{request_id}/continue`

```json
{
  "session_id": "ussd-session-1001",
  "tracking_id": "ussd-019acb20-7b90-7a21-a7a0-0a1b2c3d4e5f",
  "input": "254712345678"
}
```

The receiver queues a `type=ussd, action=continue` job for the Android device, repeating the original `tracking_id` unchanged. The tracking ID is carried in the job JSON because a long-poll response can contain multiple jobs with different tracking IDs; the app echoes it in the callback HTTP header and JSON body. The agent submits that value when its active USSD dialog is ready.

To inspect a transaction, provide:

- `GET /api/v1/requests/{request_id}` — status and event history.
- `POST /api/v1/requests/{request_id}/cancel` — cancel a queued job or active session where possible.

### Acknowledgement returned to the requesting application

The receiver must authenticate this request with the paired device headers before accepting it. For GET status requests, send `Authorization: Bearer <DEVICE_API_KEY>`, `X-Device-ID: <DEVICE_UUID>` and `Accept: application/json`. For POST continuation/cancellation requests, also send `Content-Type: application/json`.


Return HTTP 202 when accepted into the queue:

```json
{
  "success": true,
  "request_id": "example-request-9001",
  "job_id": "job-9001",
  "device_id": "9d6c8e7a-3b42-4f31-a2c9-8b7f12345678",
  "status": "queued"
}
```

The request ID must be unique within the requesting application. Enforce the Idempotency-Key so retries cannot create duplicate chargeable actions.

This is an example receiver-owned enqueue endpoint, not an endpoint called by Android. The receiver validates the paired Device ID and device API key before processing the request, checks that the target device is authorised for the requested operation, assigns/validates unique job and request IDs, and durably writes the job to the same queue read by `GET /api/v1/agent/jobs/next`. Only after the queue write commits should it return HTTP 202. The receiver may expose a different application-facing path or payload for its own applications; the Android-facing polling/result paths and payload contracts in this document remain the compatibility boundary.

A minimum persisted job contains `job_id`, `request_id`, `device_id`, `type`, `action` and the fields required by the operation. SMS requires `to` and `message`; USSD requires `code` and may include `inputs`, `tracking_id`, `session_id` or `input` as appropriate. The poll handler must fetch eligible jobs from this same durable store, scoped to the authenticated device.

### Results sent back to the requesting application

The receiver should retain the status and event history and, where configured, POST events to a pre-registered HTTPS callback URL. Do not accept arbitrary callback destinations from an untrusted request body.

Example callback:
```json
{
  "event_id": "evt-10001-2",
  "request_id": "example-request-9001",
  "job_id": "job-9001",
  "device_id": "9d6c8e7a-3b42-4f31-a2c9-8b7f12345678",
  "type": "sms",
  "status": "delivered",
  "result": {
    "recipient": "254712345678",
    "sim_slot": 1
  },
  "timestamp": "2026-11-27T17:03:00+03:00"
}
```

Sign callbacks with an application-specific HMAC-SHA256 secret and include a timestamp and unique event ID. The receiver and requesting application should reject stale timestamps and duplicate event IDs. The requesting application must verify the signature before trusting a callback.

## 4. Device identity and authentication

The Android app does not call a device-registration endpoint. Before connecting, copy the app-generated device UUID and its per-device bearer API key into the Sokoni website's device-pairing configuration. The receiver stores the Device ID and the SHA-256 hash of the API key in private server-side storage. Authenticate every device request with `Authorization: Bearer <DEVICE_API_KEY>` and `X-Device-ID: <DEVICE_UUID>`. Verify that the supplied key is authorised for that exact UUID and the requested operation. The app sends these headers with health checks, job polling and result callbacks; it does not send a registration payload.

## 5. Receiver server health check

`GET /api/v1/agent/health` is an endpoint hosted by the **receiver server**. It requires `Authorization: Bearer <DEVICE_API_KEY>`, `X-Device-ID: <DEVICE_UUID>` and `Accept: application/json`. The Android app sends this GET request only when the user selects **Test receiver server** on the Home page. It checks whether the receiver server responds; it does not check the Android app's reachability and is not an inbound endpoint on the phone.

The receiver should authenticate the device key and return HTTP 200:
```json
{"success": true, "protocol_version": "1", "server_time": "2026-11-27T14:00:00Z"}
```

The `/api/v1/` prefix identifies the receiver-agent API protocol version. It is independent of the Android app release number (for example, app version 2.0.0). Do not change the route merely because a new app version is released. Change the API prefix only when a deliberately incompatible API protocol is introduced and documented.

## 6. Optional app-to-server heartbeat

There is **no fixed heartbeat route** in this protocol. The receiver developer chooses and implements the endpoint URL, which may be a PHP file or any HTTPS path, for example `https://example.com/gateway-heartbeat.php`.

The user enters that complete URL in the app's **Heartbeat URL** setting. The heartbeat POST also includes `Authorization: Bearer <DEVICE_API_KEY>`, `X-Device-ID: <DEVICE_UUID>`, `Accept: application/json` and `Content-Type: application/json`; it uses the same Sokoni-saved pair. When heartbeat is enabled, the Android app sends a POST approximately every 60 seconds to that exact URL. No fixed heartbeat route is imposed by this protocol. The app does not derive the URL from the receiver URL or send heartbeat requests to the SMS/result receiver URL unless the user explicitly enters the same URL.

The POST JSON body contains `device_id`, `device_name`, `app_version`, `android_sdk` and `timestamp`. The receiver endpoint should authenticate the device key, validate the device ID, update its last-seen/online record, and return HTTP 200 with a JSON acknowledgement. Heartbeat is optional, can be switched off in Settings, and is not an SMS or USSD result event.

## 7. Device job polling

`GET /api/v1/agent/jobs/next?device_id=<UUID>&wait_seconds=3&limit=20`

Send `Authorization: Bearer <DEVICE_API_KEY>`, `X-Device-ID: <DEVICE_UUID>` and `Accept: application/json` headers. This is HTTPS long-polling. The Android app sets `wait_seconds=3` and immediately starts another poll when the current poll returns without a job; it does not sleep for 3 seconds between polls. The receiver should return a job as soon as one is available, or HTTP 204 when the 3-second wait expires. Return HTTP 200 with a job (or a `jobs` array of up to 20 jobs):
```json
{
  "job": {
    "job_id": "job-10001",
    "request_id": "request-10001",
    "device_id": "9d6c8e7a-3b42-4f31-a2c9-8b7f12345678",
    "type": "sms",
    "action": "send",
    "sim_slot": 1,
    "to": "254712345678",
    "message": "Your payment has been received."
  }
}
```

Return jobs only for the authenticated device. Return either one legacy `job` object or a `jobs` array containing up to 20 jobs so Android can buffer request bursts locally. Jobs need unique IDs, expiry, idempotency keys and a lease/acknowledgement strategy. Do not blindly redeliver chargeable operations. The Android client persists requests in an encrypted SQLite queue, deduplicates by both `job_id` and `request_id`, and executes one telephony operation at a time.

The job poll handler reads from the persistent queue populated by your application-facing enqueue route (for example, section 3's `POST /api/v1/requests`). Use an atomic claim/lease so concurrent poll requests cannot claim the same pending row. The enqueue API path is your receiver's choice; the Android app only calls this polling path. Return HTTP 204 with no job when the long-poll expires with no eligible work.

## 8. SMS job

Required: `type=sms`, `action=send`, `to` (7–15 digit international number, optional leading +), `message`, `job_id`, `request_id`. Optional: `sim_slot` (1-based; defaults to 1).

The app reports separate events:
- `accepted`: Android accepted the send request.
- `sent`: Android's sent callback succeeded.
- `delivered`: a carrier delivery report was received.
- `send_failed` or `delivery_report_failed`: corresponding event failed.

A carrier may not provide delivery reports. Never treat `sent` as `delivered`.

## 9. Incoming SMS

Ordinary incoming SMS messages are never forwarded to the receiver. The broadcast receiver intentionally performs no forwarding. The server receives only results generated by explicit gateway SMS jobs and app-initiated/server-triggered USSD operations.

## 10. Direct USSD

A direct request uses `type=ussd`, `action=execute`, `code` (for example `*188#`), job/request IDs and optional 1-based `sim_slot`. With no `inputs`, the app calls Android's TelephonyManager USSD API and returns one response or a failure.

## 11. Chained / interactive USSD

To start a preloaded chain:
```json
{
  "job_id": "job-ussd-10",
  "request_id": "session-ussd-10",
  "device_id": "9d6c8e7a-3b42-4f31-a2c9-8b7f12345678",
  "type": "ussd",
  "action": "execute",
  "sim_slot": 1,
  "code": "*188#",
  "inputs": ["3", "254712345678"]
}
```

The app opens the visible carrier USSD dialog and, with the user-enabled Accessibility Service, enters each queued value when an editable prompt appears. Inputs are entered one at a time with a minimum 2-second delay between submissions, not sent as one concatenated string. Every server-triggered execute job MUST include a unique tracking_id; continuation and cancel jobs MUST repeat the same tracking_id and session_id.

For unpredictable menus:
1. Android reports `screen_updated` with `session_id` and the visible prompt text.
2. The receiver interprets the prompt and creates a `continue` job:
```json
{
  "job_id": "job-next",
  "request_id": "request-next",
  "type": "ussd",
  "action": "continue",
  "session_id": "session-ussd-10",
  "tracking_id": "ussd-019acb20-7b90-7a21-a7a0-0a1b2c3d4e5f",
  "input": "2"
}
```
3. Android queues that input and submits it when the active USSD dialog presents an editable field.

Cancel with `type=ussd`, `action=cancel` and the active `session_id`. Limit to one active interactive session per SIM and expire sessions (suggested default 120 seconds). Some OEM/carrier dialogs expose only buttons or proprietary overlays; automation cannot be guaranteed on all phones.

## 12. Device result callback and delivery acknowledgement

The Android agent sends each result event to:

`POST /api/v1/agent/results`

The request includes `Authorization: Bearer <DEVICE_API_KEY>`, `X-Device-ID: <DEVICE_UUID>`, `Accept: application/json` and `Content-Type: application/json`.

Example request:
```json
{
  "protocol_version": "1",
  "event_id": "6d0b2c8e-9e9c-4b80-a35a-21f03c15b65c",
  "device_id": "9d6c8e7a-3b42-4f31-a2c9-8b7f12345678",
  "job_id": "job-10001",
  "request_id": "request-10001",
  "type": "sms",
  "status": "delivered",
  "result": {"recipient": "254712345678", "sim_slot": 1},
  "timestamp": "2026-11-27T14:03:00Z"
}
```

Every USSD callback includes the unchanged `tracking_id` in the JSON envelope and the `X-USSD-Tracking-ID` HTTP header. Ordinary incoming SMS is not forwarded and no `sms.incoming` event is emitted. Up to four independent callback events can be sent concurrently, each retaining its own acknowledgement and retry state.

The receiver MUST return HTTP 200 and this JSON acknowledgement:
```json
{
  "success": true,
  "event_id": "6d0b2c8e-9e9c-4b80-a35a-21f03c15b65c"
}
```

- HTTP 202, other 2xx codes, missing/invalid JSON, `success:false`, or a different `event_id` are NOT delivery confirmation. The app keeps the event pending.
- The receiver must durably store/process the event before returning the acknowledgement.
- Treat `event_id` as an idempotency key. If the same event is received again, do not process it twice; return HTTP 200 with `success:true` and the same `event_id` after confirming the original event was stored.
- The app persists outgoing events in a separate encrypted SQLite outbox before attempting transmission. It retries failed/unconfirmed delivery up to 6 attempts per retry batch, spaced 10 seconds apart. After a batch it waits 5 minutes before another batch; validated network restoration triggers an immediate retry. It retains pending events for up to 12 hours from creation, then expires them.
- Pending callback records are separate from diagnostic logs and incoming-job records. The 02:00 maintenance task must not truncate, reset, or delete this outbox. Its identifiers are UUIDs and are never reset to 1.
- Delivery is at-least-once, not exactly-once: if the receiver stores an event but its HTTP 200 response is lost, the app will retry it. Receiver-side idempotency by `event_id` is therefore mandatory.
- A successful HTTP 200 acknowledgement confirms that the receiver accepted and durably recorded the callback event. It does NOT prove that an SMS reached its recipient or that a USSD transaction succeeded commercially.

The acknowledgement is sent by the receiver to the Android app's result POST. It is not a callback URL that Android must receive. If the original requesting application also needs the result, your receiver can separately expose a status endpoint or send a secured webhook to that application after it stores the event. That server-to-application notification is an independent integration you design and document; it does not replace the Android `/api/v1/agent/results` acknowledgement.

Known statuses: `accepted`, `sent`, `delivered`, `send_failed`, `delivery_report_failed`, `completed`, `failed`, `screen_updated`, `input_submitted`, `input_queued`, `cancelled`, `received`, `timeout`.

For every final USSD callback, `result.response` and `result.last_response` contain the last visible carrier response. The app also sends `session_ended: true`, `end_reason` and `carrier_outcome`. A confirmation/accept/decline prompt is classified as `confirmation_required`; explicit failure wording as `carrier_reported_failure`; clear affirmative carrier wording as `carrier_text_indicates_success`; other text is `unclassified`. These labels describe the returned text only and do not guarantee a commercial transaction outcome.

## 13. Error response

Use meaningful HTTP status codes. The current EUJOR receiver uses this general error shape:
```json
{
  "success": false,
  "error": "The request could not be authenticated or processed."
}
```

For the specific partial-match case on `GET /api/v1/agent/jobs/next`, use the `credential_mismatch` response documented in section 2. Do not assume every endpoint returns the same HTTP status for every authentication failure.

Do not include secrets or sensitive request values in error bodies.

## 14. Receiver security checklist

1. TLS only; reject clear-text HTTP.
2. Validate the paired Device ID and device API key on every protected route; support key rotation and revocation.
3. Verify key-to-device binding on every device request.
4. Authorise capabilities separately (SMS send/receive and USSD).
5. Validate JSON types, field lengths, recipient, USSD code and SIM slot.
6. Rate-limit by requesting application and device; enforce job expiry and deduplication.
7. Authenticate result callbacks with the device key and verify job ownership.
8. Sign outgoing application callbacks with a separate per-application HMAC secret.
9. Keep audit logs but redact message bodies, OTPs, PINs and USSD input values.
10. Use pre-registered HTTPS callback destinations to prevent SSRF and callback abuse.
11. Require explicit authorisation for operations that can spend money or change accounts.
12. Never allow unauthenticated clients to trigger arbitrary SMS or USSD requests.


## 15. Android local queue, concurrency and retention

- The poll response may be either a single `job` or a `jobs` array (maximum 20). The agent stores incoming requests in an encrypted SQLite database and supports up to 500 pending jobs.
- Queue states are `queued`, `processing`, `completed`, `failed`, `timed_out`, `cancelled` and `expired`.
- Only one telephony operation is dispatched at a time. SMS holds the execution slot until Android reports `sent` or `send_failed`, with a 120-second fallback timeout if no send result arrives; a later delivery report does not hold the queue. An active USSD session holds the execution slot until its dialog closes, the user cancels, or its 120-second session timeout expires. Only `continue` and `cancel` jobs for that same session can run while the session is active. Manual USSD and SMS operations in the app use the same in-process slot guard while the gateway service is running.
- The queue enforces uniqueness for both `job_id` and `request_id`. Completed records remain available for duplicate protection for 30 days.
- If Android or the app restarts while a telephony operation is marked `processing`, the row is marked `failed` and is not replayed automatically. Automatically resending a possibly submitted SMS or repeating a chargeable USSD operation could create duplicate effects. A new request must be submitted after checking the outcome.
- Daily maintenance runs after 02:00 local device time. It deletes terminal queue records older than 30 days and diagnostic log entries older than 7 days. If the phone was off at 02:00, maintenance runs on the next app or gateway-service start. Local diagnostic log timestamps use the phone's regional timezone and include the UTC offset; if the phone timezone is UTC/GMT but the SIM/network country has exactly one timezone, that regional timezone is used. Countries with multiple timezones retain the phone's configured timezone. API callback and heartbeat timestamps use ISO 8601 with the phone's detected regional UTC offset; for example, East Africa Time is represented with +03:00. SQLite primary identifiers are not reset or reused.
- Ordinary incoming SMS is never forwarded. USSD callbacks are correlated by tracking_id; the receiver must deduplicate event_id.


## 16. Callback outbox retention and receiver requirements

Receiver implementers must follow section 12 exactly. In particular, returning HTTP 200 alone is insufficient: the JSON body must contain `success:true` and echo the submitted `event_id`. Store event IDs with a uniqueness constraint and make duplicate delivery safe. Keep deduplication records longer than the app's 12-hour retry window (24 hours or longer is recommended). Never acknowledge before the event is durably recorded.

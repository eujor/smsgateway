# Changelog

All notable changes for the two published Android versions are documented here.

## [2.0.0] - 2026-11-29

- Published the current Android application source, including the final USSD confirmation handling from the latest successful build.
- The Accessibility Service now waits until all queued USSD inputs have been submitted, then identifies and presses the final exact **OK/Okay** control. It does not select Cancel or press the final confirmation while more queued inputs remain.
- Improved interactive and chained USSD handling, including shared interactive-session launching, sequential prompt responses, input verification and protection against submitting the wrong dialog action.
- Added an in-app API map with copyable receiver URLs, HTTP methods and caller/purpose descriptions.
- Reduced the Android agent's job long-poll wait to 3 seconds and immediately polls again after an empty response.
- Updated the Home/Settings interface, connection controls, colour palette and device identity display. The app-generated device UUID is read-only and copyable; regeneration requires explicit confirmation.
- Added an independent optional heartbeat URL. When enabled, the app POSTs to the complete HTTPS URL entered in Settings without deriving or appending a path from the receiver URL.
- Added strict result-event delivery with encrypted durable storage, per-event acknowledgements, duplicate-safe event IDs, retry batches and a 12-hour pending-event lifetime.
- Final USSD events include the last visible carrier response, session end information and a conservative carrier-outcome classification. A closed dialog or submitted input is not treated as proof of a successful purchase.
- Kept ordinary incoming SMS out of gateway forwarding. Only explicit app/server-initiated operations generate gateway result callbacks.
- Updated regional timestamp handling and operational documentation.
- Documented [https://vps.eujor.tech/bundle.php](https://vps.eujor.tech/bundle.php) as an illustrative SMS-server/receiver API and [https://vps.eujor.tech/bingwa/sokoni](https://vps.eujor.tech/bingwa/sokoni) as an illustrative third-party request system. Neither is required or permanent; users can implement their own receiver, queue, request-producing applications and result acknowledgements.

## [1.0.0] - 2026-11-27

- Initial official release of the EUJOR SMS & USSD Gateway Android SIM agent.
- Added SMS sending, direct USSD and interactive/chained USSD.
- Added receiver connectivity, device identity, API-key authentication, job polling and result callbacks.
- Added encrypted local job storage, sequential telephony execution and callback retry handling.
- Added the original receiver/API integration guide.

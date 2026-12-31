# Google Play Console answers (draft) - SmartManager Installments, Play edition `com.smartmanager.installments.app`

Based on what the Play build (1.0.135) really does. Re-check this file whenever the app changes what it sends off the phone.

## What the Play build does with data (facts the answers rely on)
| Topic | Fact |
|---|---|
| Business data (customers, contracts, payments, notes) | Stays on the phone. Never sent to SmartManager servers. Backups only go to a folder / cloud storage the owner picks (Google Drive, Dropbox, E-drive through Android's file picker). Auto Backup is off. |
| Network use | Google Play Billing (purchase and subscription check, handled by Google). Currency rates: `GET https://open.er-api.com/v6/latest/USD` (no user data, only the request itself). SmartManager activation backend **only if the customer taps "restore my SmartManager license"**: e-mail address, a random installation id, a random device key, a hash-derived device id, app version. |
| Accounts | No sign-up screen. The restore flow verifies an e-mail with a one-time code against the SmartManager backend; for an e-mail that has no account it creates one. |
| Analytics / crash reporting / ads / advertising id | None. No Firebase, no ad SDKs. |
| Permissions | INTERNET and BILLING only. No contacts, location, camera, microphone, storage, SMS, phone. WhatsApp is opened with a prefilled message through an `https://wa.me` link; the app never reads WhatsApp. |
| AI assistant | **In the Play build** (optional, one-time consent screen). The first time it is used the phone is registered with the SmartManager backend (random installation id + device key). Each question goes to the backend together with the small results of read-only queries run on the phone (e.g. a customer's name, phone, balance). The backend forwards them to Cloudflare Workers AI and stores nothing (no prompts, no answers, no results): processed in memory only. |

## 1. Data safety form
**Data collection and security**
* Does your app collect or share any of the required user data types? **Yes** (only when the customer restores a license).
* Is all of the user data collected by your app encrypted in transit? **Yes** (HTTPS only).
* Do you provide a way for users to request that their data is deleted? **Yes**. Deletion URL: `https://smartmanager-activation.smartmanagers.workers.dev/delete-account` (public page, e-mail code, no app needed). In the app: Settings > Account / SmartManager license > "Delete my SmartManager account".

**Data types - declare only these**
| Data type | Collected | Shared | Optional | Purposes | Notes |
|---|---|---|---|---|---|
| Personal info > **Email address** | Yes | No | Yes (only if the user restores a license) | App functionality, Account management | Used to find the customer's license and send the one-time code. |
| **Device or other IDs** | Yes | No | Yes (only when the license restore or the AI assistant is used) | App functionality, Fraud prevention, security and compliance | Random installation id + device key. Not the advertising id. |
| Personal info > **Name**, **Phone number** (customers of the merchant) | Yes, **processed ephemerally** | No | Yes (only if the AI assistant is used) | App functionality | Sent inside AI assistant queries, forwarded to the AI provider, never stored. Mark "processed ephemerally". |
| Financial info > **Other financial info** (balances, installments) | Yes, **processed ephemerally** | No | Yes (same) | App functionality | Same: in-memory processing of the assistant's query results. |
| App activity > **Other user-generated content** (the typed question) | Yes, **processed ephemerally** | No | Yes (same) | App functionality | Not stored. |

**Do not declare** (answer "not collected"): Location, Contacts, Messages, Photos and videos, Audio, Files and docs, Calendar, Health and fitness, Web browsing, App info and performance (no crash logs / diagnostics), Payment info (Google Play handles payments; the app never sees card data).
* Customers' names / phones / addresses / balances typed by the merchant are processed **only on the device**: Google's definition of "collect" does not apply to data that never leaves the device. Backups the merchant sends to their own cloud folder are a user-initiated transfer to their own storage, not collection by us.
* Data shared with service providers (Cloudflare hosts the backend, an e-mail service sends the code) acts on our behalf and is not "sharing" under Google's definition.

## 2. Content rating (IARC questionnaire)
* E-mail: support@smartmanager.me. Category: **Utility, Productivity, Communication, or Other**.
* Violence, blood, fear, sexuality / nudity, profanity, controlled substances, gambling / simulated gambling, discrimination, hate speech: **No** to all.
* Does the app let users interact or exchange content with each other? **No**. Share the user's location with others? **No**. User-generated content visible to others? **No**.
* Does the app allow users to purchase digital goods? **Yes** (Premium subscription).
* Does the app give unrestricted internet access / a web browser? **No**.
* Expected result: the lowest rating (PEGI 3 / ESRB Everyone / USK 0 / IARC 3+). The final result is calculated by Google.

## 3. Other "App content" declarations
| Item | Answer |
|---|---|
| Privacy policy URL | https://smartmanager.me/en/privacy (add the points in "To do before production") |
| App access | All functionality is available without logging in (no credentials to give). Restoring a license is optional. |
| Ads | No, the app does not contain ads. |
| Target audience | **18 and over only**. Not designed for children; no Families program. |
| Advertising ID | Does not use it. |
| News app / COVID-19 app / Government app | No / No / No. |
| Financial features | The app is a bookkeeping tool the merchant uses to record their own installment sales. It does not lend money, hold funds, process payments or offer banking, investment or insurance. Choose "My app doesn't provide any financial features". |
| Health features | None. |
| App category / tags | Category **Business**. Tags such as Invoicing, Accounting, Productivity. |
| Subscriptions | Product `smartmanager_pro`, base plans `monthly` ($9.99) and `annual` ($99.99), free trial 7 days (new subscribers). Price, period, trial and how to cancel are shown on the subscribe screen. |

## 4. Status of the items found while preparing these answers
1. **AI assistant**: now in the Play build (release 1.0.136+). Store text, feature graphic and subscription benefits may mention it again once that build is on the track.
2. **Account deletion**: done. Backend `POST /v1/account/delete`, public page `/delete-account`, in-app buttons (direct edition account page and Play license settings), privacy policy section 11 (en/fr/ar) on smartmanager.me. Deleting cancels recurring billing first, then removes the e-mail and sign-in data, unlinks devices and revokes licenses; the anonymous customer row and payment records stay for accounting.
3. **Privacy policy**: section 11 added (optional account, one-time code e-mail, AI assistant, currency-rate request, Google Play Billing, deletion).
4. **Closed testing**: if the developer account was created after November 2023, a closed test with 12+ testers for 14 days is required before production access.
5. **Screenshots**: at least two phone screenshots per listing language (still to provide).

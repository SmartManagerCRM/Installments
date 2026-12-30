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
| AI assistant | **Not in the Play build today** (it needs the activation backend, which the Play build does not use unless the license is restored). If it is added to the Play build, redo the Data safety form: the assistant sends the question and the small result of the on-phone query to SmartManager. |

## 1. Data safety form
**Data collection and security**
* Does your app collect or share any of the required user data types? **Yes** (only when the customer restores a license).
* Is all of the user data collected by your app encrypted in transit? **Yes** (HTTPS only).
* Do you provide a way for users to request that their data is deleted? **Yes** - give the deletion page URL (see "Account deletion" below). Until that page exists, do NOT answer Yes.

**Data types - declare only these**
| Data type | Collected | Shared | Optional | Purposes | Notes |
|---|---|---|---|---|---|
| Personal info > **Email address** | Yes | No | Yes (only if the user restores a license) | App functionality, Account management | Used to find the customer's license and send the one-time code. |
| **Device or other IDs** | Yes | No | Yes (same condition) | App functionality, Fraud prevention, security and compliance | Random installation id + device key tied to the license. Not the advertising id. |

**Do not declare** (answer "not collected"): Location, Contacts, Messages, Photos and videos, Audio, Files and docs, Calendar, Health and fitness, Web browsing, App activity, App info and performance (no crash logs / diagnostics), Financial info (Google Play handles payments; the app never sees card data), Personal info other than e-mail.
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

## 4. To do before production (found while preparing these answers)
1. **Store text vs. the Play build**: the AI assistant is not in the Play build, so remove it from the Play listing (short and full description, feature graphic, subscription benefits) or add the assistant to the Play build first.
2. **Account deletion**: Google requires an in-app path AND a web link to delete the account when the app lets people create one, and the restore e-mail flow can create one. The backend has no delete function yet: add `POST /v1/account/delete`, a "delete my SmartManager account" button next to "Remove this license from this phone", and a deletion section on the privacy page; then use that URL in the Data safety form.
3. **Privacy policy**: mention the optional SmartManager account (e-mail, installation id, device key), the one-time code e-mail, Google Play Billing, the currency-rate request, and that business data stays on the device.
4. **Closed testing**: if the developer account was created after November 2023, a closed test with 12+ testers for 14 days is required before production access.
5. **Screenshots**: at least two phone screenshots per listing language.

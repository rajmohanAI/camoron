# Camoron Plus on Google Play Billing

Camoron Plus is one **one-time, non-consumable in-app product**. Everything is free for 90 days from
first launch; after that, Plus keeps every on-device feature open for good. (Usage-based cloud features
are separate and not built yet.)

## How the app does it

- `data/billing` talks to Google Play Billing Library 9 (`com.android.billingclient:billing`).
- Product id: **`camoron_plus`** (`PLUS_PRODUCT_ID` in `PlusPurchases.kt`).
- On start, and every time the app comes back to the front, the app asks Play what is owned and what
  Plus costs. The answer is remembered on the phone (`purchase.json`), so Plus stays unlocked offline.
- New purchases are acknowledged at once (Play refunds purchases left unacknowledged for 3 days; a failed
  acknowledge is retried on the next check).
- Pending payments (cash, some UPI and bank payments) don't unlock until Play says they're paid.
- A refund or revoked purchase disappears from Play's answer, and Plus locks again at the next check.
- No server. If `camoron.playLicenseKey` is set (see below), purchases whose Play signature doesn't
  match the app's licence key are ignored.
- The price shown is Play's, for the buyer's country; the app never hard-codes ₹299.
- UI: the lock dialog (`feature/plus`, `PlusLockedDialog`) has Buy and Restore purchase; Profile's trial
  card has the same buttons during and after the trial.

## Play Console setup (once the developer account exists)

1. Upload a signed build (`.aab`) with the Billing permission to any testing track (internal is fine).
   Play only lets you create in-app products after a build that uses Billing has been uploaded.
2. Monetise > Products > In-app products > Create product:
   - Product ID: `camoron_plus` (can never be changed or reused)
   - Name: Camoron Plus; description: "Keep every Camoron feature after the free trial, for good."
   - Default price: ₹299 (let Play convert other countries, or set them by hand). Activate it.
3. Monetise > Monetisation setup > Licensing: copy the Base64 public key and add it to
   `gradle.properties` as `camoron.playLicenseKey=...` (it is public, so it can be committed), or set
   the `PLAY_LICENSE_KEY` environment variable in CI.
4. Settings > License testing: add the testers' Google accounts. Their purchases are free test purchases
   (choose "Test card, always approves" or "slow test card" to try pending payments).
5. Install the app from the testing track (or a build with the same package and signing key) on a phone
   signed in with a tester account, and check: price shows on Buy; buying unlocks; Restore on a second
   phone unlocks; a refund in Order management locks again after reopening the app.

Until step 2 is done the Buy button is disabled and the dialog says Camoron Plus isn't on sale yet.

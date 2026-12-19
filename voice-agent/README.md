# Jarvis Voice Desk

Voice Desk is a separate Node service in the Jarvis repository. It connects a business phone number to OpenAI Realtime and gives the owner one dashboard for calls, contact permissions, WhatsApp messages and Gmail. The Android app, Windows companion and their private network configuration work independently.

## Run the demo

From the Jarvis repository root, with Node.js 22.13 or newer:

```powershell
Set-Location voice-agent
npm ci
npm start
```

Open <http://127.0.0.1:4317>. Play the sample greeting using your browser’s speech engine, simulate an incoming call, or place a simulated callback to a seeded contact. Demo calls and messages stay in the local demo database. To run the provider and audio simulation tests, use `npm test`.

## Deploy to Vercel

Deploy this directory as a separate Express project, with Fluid compute enabled. If importing the GitHub repository in the Vercel dashboard, set **Root Directory** to `voice-agent`. The repository root contains a separate website.

Connect a **private Vercel Blob** store to the project's Production environment. Add a production-only `OPERATOR_TOKEN` as a secret and use it to unlock the dashboard. The app uses the Vercel production URL by default. Set `PUBLIC_ORIGIN` explicitly if you use a different canonical domain for provider callbacks.

Private Blob stores live records across function instances. Local runs still use SQLite. Vercel uses the same WebSocket routes as the standalone process. On Vercel, individual calls are limited to 270 seconds to leave room below the 300-second Function limit. The provider credentials below are still required to make or answer calls and exchange messages.

On Android, open the production URL in Chrome, enter the operator token, and use Chrome's **Add to home screen** shortcut. The shortcut opens Voice Desk. To use your existing Airtel number for calls, arrange the same-number SIP routing below.

[Vercel Express deployment](https://vercel.com/docs/frameworks/backend/express) · [Vercel WebSockets](https://vercel.com/docs/functions/websockets) · [Vercel Blob](https://vercel.com/docs/vercel-blob)

## Connect a live account

1. Copy `.env.example` to `.env` in `voice-agent`. Set `APP_MODE=live`, `PUBLIC_ORIGIN`, `OPENAI_API_KEY` and `OPERATOR_TOKEN`. Keep these values out of Git and webhook access logs.
2. For a standalone deployment, run one Node process with a persistent private data volume and an HTTPS reverse proxy that forwards WebSocket upgrades. The public origin must match the configured origin, without a path. Keep the Android and Windows companion on their existing network.

   ```powershell
   node -e "console.log(require('node:crypto').randomBytes(32).toString('base64url'))"
   ```

3. Open the dashboard at the public origin and unlock it with the operator token. The dashboard checks whether integrations are configured. Place one test call to an approved test contact and verify that the provider responds before using the service with customers.

### Talk to Jarvis in the browser

Unlock the live dashboard on a secure origin, select **Talk to Jarvis**, and allow microphone access. This uses the project's Vercel AI Gateway identity. Local live runs can supply `AI_GATEWAY_API_KEY`. If Gateway requests account verification or model access, complete that step in your Vercel account. No phone number or telephony provider is needed for this browser session.

The browser sends microphone audio through the private Voice Desk WebSocket to AI Gateway. Browser conversations do not place calls, access the inbox, or save a transcript in Voice Desk.

### Calls on your existing Airtel number

An ordinary Airtel mobile SIM does not expose call audio to Jarvis on Android or Vercel. Ask Airtel Business whether it can provision your **exact existing mobile number** for SIP termination and authorize the same number as the outgoing caller ID. Airtel's published business SIP product does not establish eligibility for an existing mobile SIM. If Airtel cannot provision your number, this same-number integration cannot be activated. Do not turn on SIM forwarding for this setup.

- **Incoming calls.** In your OpenAI project, enable GPT-Live SIP and create a webhook subscribed to `live.transport.incoming` at `https://YOUR_DOMAIN/hooks/airtel/sip`. Set `OPENAI_API_KEY`, `OPENAI_WEBHOOK_SECRET` and your `AIRTEL_NUMBER` in E.164 format. Have Airtel route just that number to `sip:YOUR_OPENAI_PROJECT_ID@sip-in.api.openai.com;transport=tls` if the carrier's SIP hosts are in India. Ask the carrier to keep your number in the SIP `To` header. After provisioning, enable `AIRTEL_SIP_INBOUND` and test a call to your usual number.
- **Outgoing calls.** Use the TLS SIP endpoint and Digest credentials that Airtel issues for the number. Set `AIRTEL_SIP_PROVIDER_URL`, `AIRTEL_SIP_USERNAME` and `AIRTEL_SIP_PASSWORD`. Confirm authorized caller ID and applicable automated commercial-call requirements with Airtel before setting `AIRTEL_SIP_OUTBOUND=true`. Save the recipient's callback permission on the contact record.
- **Call experience.** The agent identifies itself, can save a short note or request a human callback, and can check an authorized Google calendar. Set `VOICE_BOOKING=true` to allow confirmed inbound calendar bookings. This saves a calendar event without sending an invitation. SIP sessions are capped at four minutes to fit within the Vercel function deadline.

[Airtel Business SIP](https://www.airtel.in/b2b/sip-trunk) · [OpenAI GPT-Live SIP](https://developers.openai.com/api/docs/guides/voice-sip?api=realtime) · [TRAI commercial communications regulations](https://www.trai.gov.in/sites/default/files/2026-11/CR_10112026.pdf#page=13)

### WhatsApp messages and calls

| Channel | Provider configuration |
| --- | --- |
| Meta Cloud API messaging | Set `WHATSAPP_MESSAGING_PROVIDER=meta`, enter the Meta values, and subscribe the app to message webhooks at `https://YOUR_DOMAIN/hooks/meta`. Match the phone-number ID to the configured account. |
| Twilio messaging | Set `WHATSAPP_MESSAGING_PROVIDER=twilio` and set the Twilio account SID, auth token, and WhatsApp sender number in E.164 format. Set the sender’s incoming message webhook to `POST https://YOUR_DOMAIN/hooks/twilio/messages`. |
| Twilio WhatsApp voice | Activate Business Calling on the sender, set `TWILIO_ENABLE_CALLING=true`, and set the voice webhook to `POST https://YOUR_DOMAIN/hooks/twilio/voice`. For messaging and voice on the same Twilio sender, use the Twilio messaging configuration above. |

After saving message opt-in for a contact, you can send a text reply during the 24-hour window after their last message. Outside it, use a provider-approved template that needs no variables. Use the Meta template name and language or a Twilio Content SID. Voice calling also requires a WhatsApp call grant. Send a Twilio `VOICE_CALL_REQUEST` template from the active conversation and verify the recipient’s acceptance appears in Contacts. The voice webhook receives inbound WhatsApp calls. Twilio routes those calls through the voice stream, while requests for a human are saved as callbacks.

[Meta Cloud API](https://developers.facebook.com/documentation/business-messaging/whatsapp/overview) · [WhatsApp Business Policy](https://business.whatsapp.com/policy) · [Twilio setup and call permissions](https://www.twilio.com/docs/voice/whatsapp-business-calling)

### Gmail and Calendar

Enable the Gmail and Calendar APIs on a Google Cloud project. Create a web OAuth client and register `https://YOUR_DOMAIN/oauth/google/callback` as an authorized redirect URI. Add the Google account as a test user if the app is in testing. Store the client ID and secret in `.env`, then select **Connect Google** in the dashboard. You can also provide a refresh token from the same client with the scopes listed in the OAuth flow.

**Refresh Gmail** imports recent inbox subjects and snippets. The Compose form sends email. Use a dedicated Google account or designated calendar for customer appointments. Calendar booking is disabled unless you enable it.

[Google Gmail API](https://developers.google.com/workspace/gmail/api/guides/sending) · [Google Calendar API](https://developers.google.com/workspace/calendar/api/guides/create-events)

## Data and verification

- Local demo and live data use separate SQLite databases under `DATA_DIR`. Vercel uses its connected private Blob store for live data. Both hold messages, call notes, opt-in records and the Google refresh token. Restrict storage access and back up live records.
- Audio is sent to the configured providers in real time. Voice Desk does not store raw audio or transcripts. A call that ends before the model saves a note may have a blank summary. The sample greeting is browser speech.
- The dashboard records outbound provider submissions. A submitted status is not proof of delivery. If a provider response times out, inspect its activity before placing another call or sending the message again.
- WhatsApp media messages appear as placeholders. Gmail on this version imports snippets on demand. Sending email and WhatsApp messages is initiated from the dashboard.
- The tests use local data plus mocked provider connections. An actual carrier call, a WhatsApp call or message, and Google account access each need a live smoke test with your own accounts.

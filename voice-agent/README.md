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

On Android, open the production URL in Chrome, enter the operator token, and use Chrome's **Add to home screen** shortcut. The shortcut opens Voice Desk. To route incoming calls from your mobile number, first verify inbound calls on your Exotel number and then configure forwarding through your SIM provider.

[Vercel Express deployment](https://vercel.com/docs/frameworks/backend/express) · [Vercel WebSockets](https://vercel.com/docs/functions/websockets) · [Vercel Blob](https://vercel.com/docs/vercel-blob)

## Connect a live account

1. Copy `.env.example` to `.env` in `voice-agent`. Set `APP_MODE=live`, `PUBLIC_ORIGIN`, `OPENAI_API_KEY` and `OPERATOR_TOKEN`. Generate a different URL-safe token for Exotel if needed. Keep these values out of Git and webhook access logs.
2. For a standalone deployment, run one Node process with a persistent private data volume and an HTTPS reverse proxy that forwards WebSocket upgrades. The public origin must match the configured origin, without a path. Keep the Android and Windows companion on their existing network.

   ```powershell
   node -e "console.log(require('node:crypto').randomBytes(32).toString('base64url'))"
   ```

3. Open the dashboard at the public origin and unlock it with the operator token. The dashboard checks whether integrations are configured. Place one test call to an approved test contact and verify that the provider responds before using the service with customers.

### Talk to Jarvis in the browser

Unlock the live dashboard on a secure origin, select **Talk to Jarvis**, and allow microphone access. This uses the project's Vercel AI Gateway identity. Local live runs can supply `AI_GATEWAY_API_KEY`. If Gateway requests account verification or model access, complete that step in your Vercel account. No phone number or telephony provider is needed for this browser session.

The browser sends microphone audio through the private Voice Desk WebSocket to AI Gateway. Browser conversations do not place calls, access the inbox, or save a transcript in Voice Desk.

### Regular phone calls in India

- Enable AgentStream on an Exotel business number. For incoming calls, assign the number to a flow with a Voicebot applet. Use `wss://YOUR_DOMAIN/media/exotel/YOUR_EXOTEL_STREAM_TOKEN?sample-rate=24000` for bidirectional audio. Add a Connect applet after the bot if you want the flow to attempt a human transfer when the agent ends its stream, and set `EXOTEL_INBOUND_HANDOFF=true` after testing that path. The Connect applet also handles a failed or disconnected bot stream according to your flow.
- Enter the Exotel account credentials and caller ID for outgoing calls. Before enabling `ENABLE_PHONE_OUTBOUND`, coordinate the applicable A2P declaration, registration and caller ID assignment with your provider. Save the contact’s callback permission on its record.
- The service opens an OpenAI Realtime session for the call. The model can save a short summary, collect requests for a callback, and record requests to stop automated calls. With Google configured, it can check availability. Set `VOICE_BOOKING=true` to allow confirmed inbound bookings on the designated calendar. This saves a calendar event without sending an invitation.

For an Airtel SIM, test an incoming call to the Exotel number before configuring **Forward when unanswered** for the Airtel SIM. Keep your existing SIM number as the public contact number and enter the tested business number as the forwarding destination. Leave other forwarding modes as they were. Verify that the handset rings normally before an unanswered call transfers to Jarvis. [Airtel forwarding guide](https://www.airtel.in/blog/airtel-app/call-forwarding-in-airtel/)

[Exotel setup](https://developer.exotel.com/docs/getting-started/quickstart-voice-bot) · [OpenAI Realtime](https://developers.openai.com/api/docs/guides/realtime-conversations) · [TRAI commercial communications regulations](https://www.trai.gov.in/sites/default/files/2026-11/CR_10112026.pdf#page=13)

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
- Audio is sent to the configured providers in real time. This service requests no Exotel call recording and does not store raw audio or transcripts. A call that ends before the model saves a note may have a blank summary. The sample greeting is browser speech.
- The dashboard records outbound provider submissions. A submitted status is not proof of delivery. If a provider response times out, inspect its activity before placing another call or sending the message again.
- WhatsApp media messages appear as placeholders. Gmail on this version imports snippets on demand. Sending email and WhatsApp messages is initiated from the dashboard.
- The tests use local data plus mocked provider connections. An actual carrier call, a WhatsApp call or message, and Google account access each need a live smoke test with your own accounts.

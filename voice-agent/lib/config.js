import { resolve } from 'node:path';

export const config = (env = process.env) => {
  const v = (key, fallback = '') => env[key]?.trim() || fallback;
  const on = key => v(key) === 'true';
  const vercel = v('VERCEL') === '1';
  const appMode = v('APP_MODE', vercel ? 'live' : 'demo');
  const live = appMode === 'live';
  const deployedHost = v('VERCEL_PROJECT_PRODUCTION_URL');
  const origin = v('PUBLIC_ORIGIN', vercel && deployedHost ? 'https://' + deployedHost : '').replace(/\/$/, '');
  const operatorToken = v('OPERATOR_TOKEN');
  const streamToken = v('EXOTEL_STREAM_TOKEN');
  const host = v('HOST', '127.0.0.1');
  const port = Number(v('PORT', '4317'));
  const region = v('EXOTEL_REGION', 'in');
  const messaging = v('WHATSAPP_MESSAGING_PROVIDER', 'meta');
  if (!['demo', 'live'].includes(appMode)) throw Error('APP_MODE must be demo or live.');
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw Error('Invalid PORT.');
  if (!['in', 'sg'].includes(region) || !['meta', 'twilio'].includes(messaging)) throw Error('Invalid provider configuration.');
  if (vercel && !live) throw Error('Vercel deployments require live mode.');
  if (!live && !['127.0.0.1', '::1'].includes(host)) throw Error('Demo mode must bind to loopback.');
  if (live && (!/^https:\/\/[^/?#@]+$/.test(origin) || operatorToken.length < 32)) {
    throw Error('Live mode requires PUBLIC_ORIGIN (HTTPS) and OPERATOR_TOKEN (32+ characters).');
  }
  if (live && streamToken && (!/^[\w-]{32,}$/.test(streamToken) || streamToken === operatorToken)) {
    throw Error('EXOTEL_STREAM_TOKEN must be a separate URL-safe token (32+ characters).');
  }
  const exotel = {
    base: region === 'in' ? 'https://api.in.exotel.com' : 'https://api.exotel.com',
    account: v('EXOTEL_ACCOUNT_SID'), key: v('EXOTEL_API_KEY'), token: v('EXOTEL_API_TOKEN'),
    number: v('EXOTEL_CALLER_ID'), streamToken, handoff: on('EXOTEL_INBOUND_HANDOFF'),
    outbound: on('ENABLE_PHONE_OUTBOUND'),
  };
  const twilio = { account: v('TWILIO_ACCOUNT_SID'), token: v('TWILIO_AUTH_TOKEN'), number: v('TWILIO_WHATSAPP_NUMBER'), calling: on('TWILIO_ENABLE_CALLING') };
  const meta = {
    version: v('META_GRAPH_VERSION', 'v27.0'), phone: v('META_WHATSAPP_PHONE_ID'), token: v('META_ACCESS_TOKEN'),
    secret: v('META_APP_SECRET'), verify: v('META_VERIFY_TOKEN'),
  };
  const google = {
    id: v('GOOGLE_CLIENT_ID'), secret: v('GOOGLE_CLIENT_SECRET'), refresh: v('GOOGLE_REFRESH_TOKEN'),
    calendar: v('GOOGLE_CALENDAR_ID', 'primary'), timezone: v('BUSINESS_TIMEZONE', 'Asia/Kolkata'), booking: on('VOICE_BOOKING'),
  };
  const ai = { key: v('OPENAI_API_KEY'), model: v('OPENAI_REALTIME_MODEL', 'gpt-realtime-2.1-mini'), voice: v('OPENAI_REALTIME_VOICE', 'marin') };
  const timeout = Number(v('MAX_CALL_SECONDS', vercel ? '270' : '300'));
  if (!Number.isInteger(timeout) || timeout < 30 || timeout > 1800) throw Error('MAX_CALL_SECONDS must be between 30 and 1800.');
  if (vercel && timeout > 270) throw Error('MAX_CALL_SECONDS must be at most 270 on Vercel.');
  const data = resolve(v('DATA_DIR', 'data'), live ? 'live' : 'demo');
  return {
    live, vercel, origin, operatorToken, host, port, timeout, messaging, exotel, twilio, meta, google, ai, data,
    browserVoice: Boolean(live && (vercel || v('AI_GATEWAY_API_KEY'))),
    owner: v('OWNER_NAME', 'Akshat'), business: v('BUSINESS_NAME', 'Jarvis'),
    phoneIn: Boolean(live && streamToken && ai.key),
    phoneOut: Boolean(live && streamToken && ai.key && exotel.account && exotel.key && exotel.token && exotel.number && exotel.outbound),
    whatsappCalls: Boolean(live && ai.key && twilio.account && twilio.token && twilio.number && twilio.calling),
    whatsapp: Boolean(live && (messaging === 'meta' ? meta.phone && meta.token && meta.secret && meta.verify : twilio.account && twilio.token && twilio.number)),
    googleSetup: Boolean(live && google.id && google.secret),
  };
};

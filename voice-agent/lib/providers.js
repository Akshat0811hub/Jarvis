import { randomBytes, randomUUID } from 'node:crypto';
import { issue, json, str, phone, email } from './input.js';

const bearer = token => ({ Authorization: 'Bearer ' + token });
const basic = (user, password) => ({ Authorization: 'Basic ' + Buffer.from(user + ':' + password).toString('base64') });
const post = (headers, body) => ({ method: 'POST', headers, body });
const applicationJson = (token, body) => post({ ...bearer(token), 'Content-Type': 'application/json' }, JSON.stringify(body));
const form = body => new URLSearchParams(body);
const googleTokenUrl = 'https://oauth2.googleapis.com/token';
const gmailRoot = 'https://gmail.googleapis.com/gmail/v1/users/me';
const calendarRoot = 'https://www.googleapis.com/calendar/v3';
const oneDay = 86400000;

export function providers(cfg, db) {
  const { exotel, twilio, meta, google } = cfg;
  const twilioRoot = 'https://api.twilio.com/2010-04-01/Accounts/' + encodeURIComponent(twilio.account);
  const metaRoot = 'https://graph.facebook.com/' + encodeURIComponent(meta.version) + '/' + encodeURIComponent(meta.phone);
  const callback = cfg.origin + '/oauth/google/callback';
  let access = null;
  let refreshing = null;
  let bookings = Promise.resolve();

  const refreshToken = async () => (await db.get('settings', 'google'))?.refresh || google.refresh;
  const connected = async () => Boolean(cfg.googleSetup && await refreshToken());
  const googleExchange = values => json(googleTokenUrl, post({}, form({
    client_id: google.id, client_secret: google.secret, ...values,
  })), 'Google OAuth');

  async function googleAccess() {
    if (!cfg.googleSetup) throw issue('Connect Google first.', 409);
    if (access?.expires > Date.now() + 60000) return access.token;
    if (!refreshing) {
      refreshing = refreshToken().then(token => {
        if (!token) throw issue('Connect Google first.', 409);
        return googleExchange({ grant_type: 'refresh_token', refresh_token: token });
      })
        .then(result => {
          if (!result.access_token) throw issue('Google did not issue an access token.', 502);
          access = { token: result.access_token, expires: Date.now() + result.expires_in * 1000 };
          return access.token;
        }).finally(() => { refreshing = null; });
    }
    return refreshing;
  }

  async function busy(start, end) {
    if (!cfg.live) return false;
    const out = await json(calendarRoot + '/freeBusy', applicationJson(await googleAccess(), {
      timeMin: start, timeMax: end, items: [{ id: google.calendar }],
    }), 'Google Calendar');
    const results = Object.values(out.calendars || {});
    if (results.length !== 1 || results[0].errors?.length || !Array.isArray(results[0].busy)) {
      throw issue('Google could not verify calendar availability.', 502);
    }
    return results[0].busy.length > 0;
  }

  return {
    connected,
    async phoneCall(call) {
      const stream = cfg.origin.replace(/^https:/, 'wss:') + '/media/exotel/' + exotel.streamToken + '/' + call.id + '?sample-rate=24000';
      const status = cfg.origin + '/hooks/exotel/' + exotel.streamToken + '/' + call.id;
      const fields = new FormData();
      for (const [key, value] of Object.entries({
        From: call.number, CallerId: exotel.number, StreamUrl: stream, StreamType: 'bidirectional',
        TimeLimit: cfg.timeout, Record: 'false', StatusCallback: status,
      })) fields.append(key, value);
      for (const event of ['ringing', 'answered', 'terminal']) fields.append('StatusCallbackEvents[]', event);
      const url = exotel.base + '/v1/Accounts/' + encodeURIComponent(exotel.account) + '/Calls/connect.json';
      const result = await json(url, post(basic(exotel.key, exotel.token), fields), 'Exotel');
      if (!result.Call?.Sid) throw issue('Exotel did not return a call ID. Check provider activity.', 502);
      return result.Call.Sid;
    },
    async whatsappCall(call) {
      const result = await json(twilioRoot + '/Calls.json', post(basic(twilio.account, twilio.token), form({
        To: 'whatsapp:' + call.number, From: 'whatsapp:' + twilio.number,
        Url: cfg.origin + '/hooks/twilio/voice/' + call.id,
        StatusCallback: cfg.origin + '/hooks/twilio/status/' + call.id,
        TimeLimit: cfg.timeout,
      })), 'Twilio Voice');
      if (!result.sid) throw issue('Twilio did not return a call ID. Check provider activity.', 502);
      return result.sid;
    },
    async sendWhatsApp(contact, input, inWindow) {
      const text = str(input.body, 4096);
      const template = str(input.template, 100);
      const language = str(input.language, 16) || 'en_US';
      if (!contact.whatsappConsent) throw issue('Save the recipient’s WhatsApp opt-in before sending.', 409);
      if (!template && !inWindow) throw issue('Use an approved template outside the 24-hour reply window.', 409);
      if (!template && !text) throw issue('Nothing to send.');
      if (!cfg.live) return 'demo-' + randomUUID();
      if (!cfg.whatsapp) throw issue('Configure WhatsApp messaging first.', 409);
      if (cfg.messaging === 'twilio') {
        if (template && !/^HX[a-f\d]{32}$/i.test(template)) throw issue('Enter a Twilio template Content SID.');
        const result = await json(twilioRoot + '/Messages.json', post(basic(twilio.account, twilio.token), form({
          From: 'whatsapp:' + twilio.number, To: 'whatsapp:' + contact.number,
          ...(template ? { ContentSid: template } : { Body: text }),
        })), 'Twilio Messaging');
        return result.sid;
      }
      if (template && (!/^[a-z0-9_]+$/.test(template) || !/^[a-zA-Z_]+$/.test(language))) {
        throw issue('Enter an approved Meta template name and language.');
      }
      const result = await json(metaRoot + '/messages', applicationJson(meta.token, {
        messaging_product: 'whatsapp', to: contact.number.slice(1), type: template ? 'template' : 'text',
        ...(template ? { template: { name: template, language: { code: language } } } : { text: { body: text } }),
      }), 'Meta WhatsApp');
      return result.messages?.[0]?.id;
    },
    async startOAuth() {
      if (!cfg.googleSetup) throw issue('Configure the Google OAuth client first.', 409);
      const state = randomBytes(32).toString('base64url');
      await db.put('settings', 'google-state', { state, expires: Date.now() + 300000 });
      const scope = [
        'https://www.googleapis.com/auth/gmail.readonly',
        'https://www.googleapis.com/auth/gmail.send',
        'https://www.googleapis.com/auth/calendar.freebusy',
        'https://www.googleapis.com/auth/calendar.events',
      ];
      return 'https://accounts.google.com/o/oauth2/v2/auth?' + form({
        client_id: google.id, redirect_uri: callback, response_type: 'code', scope: scope.join(' '),
        access_type: 'offline', prompt: 'consent', state,
      });
    },
    async finishOAuth(code, state) {
      const pending = await db.get('settings', 'google-state');
      if (!code || !pending || pending.state !== state || pending.expires < Date.now()) throw issue('Google sign-in request expired or was cancelled.');
      if (!(await db.take('settings', 'google-state'))) throw issue('Google sign-in request already used.');
      const result = await googleExchange({ grant_type: 'authorization_code', code, redirect_uri: callback });
      if (!result.refresh_token) throw issue('Google did not return a refresh token.', 502);
      await db.put('settings', 'google', { refresh: result.refresh_token });
      access = null;
    },
    async getInbox() {
      if (!cfg.live) return [];
      const headers = bearer(await googleAccess());
      const list = await json(gmailRoot + '/messages?labelIds=INBOX&maxResults=12', { headers }, 'Gmail');
      const results = await Promise.all((list.messages || []).map(({ id }) =>
        json(gmailRoot + '/messages/' + encodeURIComponent(id) + '?format=metadata&metadataHeaders=From&metadataHeaders=Subject',
          { headers }, 'Gmail')));
      return results.map(item => {
        const header = name => item.payload?.headers?.find(x => x.name.toLowerCase() === name)?.value || '';
        const from = header('from');
        const address = email(from.match(/<([^<>]+)>$/)?.[1] || from);
        return {
          channel: 'email', direction: 'inbound', recipient: address || str(from, 200), subject: str(header('subject'), 250),
          body: str(item.snippet, 1000), created: new Date(Number(item.internalDate)).toISOString(),
          id: 'gmail-' + item.id,
        };
      });
    },
    async sendEmail(input) {
      const address = email(input.to);
      const subject = str(input.subject, 180).replace(/[\r\n]+/g, ' ');
      const body = str(input.body, 8000);
      if (!address || !subject || !body) throw issue('Enter a valid email address, subject, and message.');
      if (!cfg.live) return 'demo-' + randomUUID();
      const encodedSubject = Array.from(subject).reduce((chunks, char) => {
        const current = chunks.at(-1);
        if (Buffer.byteLength(current + char) <= 39) chunks[chunks.length - 1] += char;
        else chunks.push(char);
        return chunks;
      }, ['']).map(part => '=?UTF-8?B?' + Buffer.from(part).toString('base64') + '?=').join('\r\n ');
      const contents = Buffer.from(body).toString('base64').match(/.{1,76}/g).join('\r\n');
      const message = ['To: ' + address, 'Subject: ' + encodedSubject, 'MIME-Version: 1.0',
        'Content-Type: text/plain; charset=utf-8', 'Content-Transfer-Encoding: base64', '', contents, ''].join('\r\n');
      const result = await json(gmailRoot + '/messages/send', applicationJson(await googleAccess(), {
        raw: Buffer.from(message).toString('base64url'),
      }), 'Gmail');
      return result.id;
    },
    busy,
    book(start, end, topic, appointmentId) {
      const run = bookings.then(async () => {
        const existing = await db.get('appointments', appointmentId);
        if (existing) return existing;
        if (cfg.vercel) {
          // Claim the requested UTC day across instances before checking availability.
          const lock = 'calendar-booking';
          const held = await db.insert('locks', lock, { expires: Date.now() + 45000 }) ||
            await db.updateIf('locks', lock, row => row.expires < Date.now(), { expires: Date.now() + 45000 });
          if (!held) throw issue('Another booking is in progress. Check availability again shortly.', 409);
          try {
            return await bookSlot(start, end, topic, appointmentId);
          } finally {
            await db.take('locks', lock);
          }
        }
        return bookSlot(start, end, topic, appointmentId);
      });
      bookings = run.catch(() => {});
      return run;
    },
  };

  async function bookSlot(start, end, topic, appointmentId) {
    if (await busy(start, end)) throw issue('Calendar slot is already busy.', 409);
    const payload = { id: appointmentId, summary: topic, start: { dateTime: start }, end: { dateTime: end } };
    const saved = cfg.live ? await json(calendarRoot + '/calendars/' + encodeURIComponent(google.calendar) + '/events',
      applicationJson(await googleAccess(), payload), 'Google Calendar') : { id: appointmentId };
    return db.put('appointments', appointmentId, { start, end, topic, providerId: saved.id });
  }
}

export async function storeWhatsAppInbound(db, { id, from, body, date = Date.now() }) {
  const number = phone(from);
  if (!number || !id || !Number.isFinite(date) || date < 0 || date > Date.now() + 300000) return;
  const message = await db.insert('messages', 'wa-' + str(id, 250), {
    channel: 'whatsapp', direction: 'inbound', recipient: number, body: str(body, 4096),
    created: new Date(date).toISOString(),
  });
  if (!message) return;
  if (/^(stop|unsubscribe|opt out)[.!]?$/i.test(message.body)) {
    await db.update('contacts', number, { whatsappConsent: false });
  }
  if (date <= Date.now()) {
    await db.insert('whatsapp-window', number, { lastInbound: date }) ||
      await db.updateIf('whatsapp-window', number, row => date > row.lastInbound, { lastInbound: date });
  }
}

export const inWhatsAppWindow = async (db, number) =>
  ((await db.get('whatsapp-window', number))?.lastInbound ?? 0) > Date.now() - oneDay;

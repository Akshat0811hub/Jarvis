import { timingSafeEqual } from 'node:crypto';

export const phone = value => {
  const formatted = String(value ?? '').trim().replace(/^whatsapp:/, '').replace(/[ ()-]/g, '');
  return /^\+[1-9]\d{7,14}$/.test(formatted) ? formatted : '';
};
export const email = value => {
  const address = String(value ?? '').trim();
  return /^[A-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Z0-9-]+(?:\.[A-Z0-9-]+)+$/i.test(address) && address.length <= 254 ? address : '';
};
export const str = (value, max = 1000) => typeof value === 'string' ? value.trim().slice(0, max) : '';
export const same = (left, right) => {
  if (typeof left !== 'string' || typeof right !== 'string' || !left || !right) return false;
  const a = Buffer.from(left), b = Buffer.from(right);
  return a.length === b.length && timingSafeEqual(a, b);
};

export function issue(message, status = 400) {
  return Object.assign(new Error(message), { status });
}

export async function json(url, options, service) {
  let response;
  try {
    response = await fetch(url, { ...options, signal: AbortSignal.timeout(15000) });
  } catch {
    throw issue(service + ' did not respond. Check the provider before retrying.', 502);
  }
  if (!response.ok) {
    throw issue(service + ' rejected the request (HTTP ' + response.status + '). Check provider settings and activity.', 502);
  }
  try {
    return await response.json();
  } catch {
    throw issue(service + ' returned an unexpected response. Check provider activity.', 502);
  }
}

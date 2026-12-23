// The e2e's check of the sign-in helpers in a `marlin ts-client` client: tokens and a session
// against an app with `marlin add accounts` and `marlin add devices`, on Postgres. Usage: node dist/auth-check.js <base url>
declare const process: { argv: string[]; exit(code: number): never };
import { createClient, memoryStore, session, tokens, type StepUp } from "./api";

const baseUrl = process.argv[2];

function assert(condition: unknown, message: string): asserts condition {
  if (!condition) throw new Error(message);
}

/** Node's fetch keeps no cookies, so the session part keeps them here, as a browser would. */
function cookieJar(): typeof fetch {
  const jar = new Map<string, string>();
  return async (input, init) => {
    const request = new Request(input as Request, init);
    if (jar.size > 0) request.headers.set("Cookie", [...jar].map(([k, v]) => `${k}=${v}`).join("; "));
    const response = await fetch(request);
    for (const cookie of response.headers.getSetCookie()) {
      const pair = cookie.split(";")[0];
      const name = pair.slice(0, pair.indexOf("="));
      const value = pair.slice(pair.indexOf("=") + 1);
      if (value === "" || /max-age=0/i.test(cookie)) jar.delete(name);
      else jar.set(name, value);
    }
    return response;
  };
}

/** The current code of an authenticator app for a base32 secret (RFC 6238: SHA-1, 30 s, 6 digits). */
async function totp(secret: string): Promise<string> {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  let bits = "";
  for (const c of secret.replace(/=+$/, "").toUpperCase()) bits += alphabet.indexOf(c).toString(2).padStart(5, "0");
  const key = new Uint8Array(Math.floor(bits.length / 8)).map((_, i) => parseInt(bits.slice(i * 8, i * 8 + 8), 2));
  const counter = new DataView(new ArrayBuffer(8));
  counter.setBigUint64(0, BigInt(Math.floor(Date.now() / 30_000)));
  const hmac = await crypto.subtle.importKey("raw", key, { name: "HMAC", hash: "SHA-1" }, false, ["sign"]);
  const mac = new Uint8Array(await crypto.subtle.sign("HMAC", hmac, counter.buffer));
  const at = mac[19] & 0xf;
  const number = ((mac[at] & 0x7f) << 24) | (mac[at + 1] << 16) | (mac[at + 2] << 8) | mac[at + 3];
  return String(number % 1_000_000).padStart(6, "0");
}

async function main() {
  const email = `ada-${Date.now()}@example.com`;
  const password = "correct horse battery";

  // Tokens: kept from sign-in, sent as Bearer.
  const store = memoryStore();
  const seen: string[] = [];
  let signedOut = 0;
  const signOuts = () => signedOut;   // read through a call: TypeScript doesn't see the callback change it
  const asked: (string | undefined)[] = [];
  let recovery: string[] = [];
  const onStepUp: StepUp = async ({ error, maxAge }) => {
    asked.push(error?.message);
    assert(maxAge === 600, `max_age from WWW-Authenticate: ${maxAge}`);
    return asked.length === 1 ? { method: "recovery", code: "wrong-code" } : { method: "recovery", code: recovery.shift()! };
  };
  const auth = tokens({ store, onStepUp, onSignedOut: () => signedOut++ });
  const api = createClient({ baseUrl, auth, onRequest: (r) => void seen.push(`${r.method} ${new URL(r.url).pathname}`) });

  await api.accounts.register({ body: { email, password } });
  const signIn = await api.accounts.signIn({ body: { email, password } });
  assert("accessToken" in signIn && (await auth.signedIn()), `sign-in keeps the tokens: ${JSON.stringify(Object.keys(signIn))}`);
  assert((await api.accounts.me()).email === email, "me with the kept token");

  // Devices: the client sent its key with the sign-in, so this device is listed, as the current one.
  const devices = await api.devices.list();
  assert(devices.length === 1 && devices[0].current, `this device, marked current: ${JSON.stringify(devices)}`);
  const renamed = await api.devices.rename({ id: devices[0].id!, body: { name: "e2e laptop" } });
  assert(renamed.name === "e2e laptop", `renamed: ${JSON.stringify(renamed)}`);

  // A token the server refuses: five calls at once wait for one refresh, then all go through.
  const kept = JSON.parse((await store.getItem("marlin.tokens"))!);
  await store.setItem("marlin.tokens", JSON.stringify({ ...kept, accessToken: "not-a-token" }));
  seen.length = 0;
  const all = await Promise.all([1, 2, 3, 4, 5].map(() => api.accounts.me()));
  assert(all.every((a) => a.email === email), "every call went through after refreshing");
  assert(seen.filter((s) => s === "POST /auth/refresh").length === 1, `one refresh for five 401s: ${seen}`);

  // An expired token is refreshed before the call, without a 401 first.
  const now = JSON.parse((await store.getItem("marlin.tokens"))!);
  await store.setItem("marlin.tokens", JSON.stringify({ ...now, expiresAt: Date.now() - 1000 }));
  seen.length = 0;
  await api.accounts.me();
  assert(seen.join() === "POST /auth/refresh,GET /auth/me", `refreshed first: ${seen}`);

  // Step-up: a @SecondFactor route answers 401 insufficient_user_authentication; onStepUp is asked,
  // asked again after a wrong code, and the call is repeated with the new tokens.
  const setup = await api.mfa.startTotp();
  recovery = (await api.mfa.confirmTotp({ body: { code: await totp(setup.secret!) } })).recoveryCodes!;
  const fresh = await api.mfa.newRecoveryCodes();
  assert(asked.length === 2 && asked[0] === undefined && asked[1] !== undefined, `asked twice, then with the error: ${JSON.stringify(asked)}`);
  assert(fresh.recoveryCodes!.length > 0, "the route ran after stepping up");
  recovery = fresh.recoveryCodes!;

  // A second factor at sign-in: a challenge instead of tokens, finished with a code.
  await auth.signOut();
  assert(signOuts() === 1 && !(await auth.signedIn()), "signOut forgets the tokens");
  const challenged = await api.accounts.signIn({ body: { email, password } });
  assert("challenge" in challenged && challenged.methods?.includes("recovery"), `a challenge: ${JSON.stringify(Object.keys(challenged))}`);
  await api.accounts.completeSignIn({ body: { challenge: challenged.challenge!, method: "recovery", code: recovery.shift()! } });
  assert((await api.accounts.me()).email === email, "signed in after the second factor");

  // A refresh token the server no longer takes signs the client out.
  const stale = JSON.parse((await store.getItem("marlin.tokens"))!);
  await api.accounts.signOut({ body: { refreshToken: stale.refreshToken } });
  await store.setItem("marlin.tokens", JSON.stringify({ ...stale, accessToken: "not-a-token" }));
  const refused = await api.accounts.me().result();
  assert(!refused.ok && refused.status === 401 && signOuts() === 2 && !(await auth.signedIn()), `signed out: ${refused.status} ${signOuts()}`);

  // A session: cookies, and the CSRF token on changes.
  const other = `grace-${Date.now()}@example.com`;
  await api.accounts.register({ body: { email: other, password } });
  const jar = cookieJar();
  const csrf: (string | null)[] = [];
  let ended = 0;
  const browser = () => {
    const auth = session({ onStepUp, onSignedOut: () => ended++ });
    const client = createClient({
      baseUrl,
      fetch: jar,
      auth,
      onRequest: (r) => void (r.method === "POST" || r.method === "DELETE" ? csrf.push(r.headers.get("X-CSRF-Token")) : null),
    });
    return { auth, web: client };
  };
  const { web } = browser();
  const started = await web.accounts.startSession({ body: { email: other, password } });
  assert("csrfToken" in started, `a session: ${JSON.stringify(Object.keys(started))}`);
  assert((await web.accounts.me()).email === other, "me with the cookie");
  asked.length = 0;
  const webSetup = await web.mfa.startTotp();
  recovery = (await web.mfa.confirmTotp({ body: { code: await totp(webSetup.secret!) } })).recoveryCodes!;
  assert(csrf.at(-1) === started.csrfToken, "the CSRF token goes with a change");

  // After a reload the token is read again from the session route, and a step-up gives the
  // session a new one, used when the call is repeated.
  const reloaded = browser();
  await reloaded.web.mfa.newRecoveryCodes();
  assert(asked.length === 2, `the session stepped up: ${JSON.stringify(asked)}`);
  assert(csrf.at(-1) !== null && csrf.at(-1) !== started.csrfToken, `the step-up's new CSRF token was used: ${csrf}`);

  // Signing out ends the session; the cookie no longer works.
  await reloaded.auth.signOut();
  assert(ended === 1, "onSignedOut after signOut");
  const after = await reloaded.web.accounts.me().result();
  assert(!after.ok && after.status === 401, `the session ended: ${after.status}`);
  console.log("ts-client auth OK");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});

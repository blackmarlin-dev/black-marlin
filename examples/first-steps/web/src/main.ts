import { ApiError, createClient, tokens } from "./api.ts";

const auth = tokens();
const api = createClient({ baseUrl: process.env.API_URL ?? "http://localhost:6275", auth });

/** Runs a call that may have been made on an earlier run: then the server answers 409. */
async function once(call: () => Promise<unknown>): Promise<void> {
  try {
    await call();
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 409)) throw e;
  }
}

const email = "ada@example.com";
const password = "correct horse battery";
await once(() => api.accounts.register({ body: { email, password } }));
await api.accounts.signIn({ body: { email, password } });

await once(() =>
  api.bookmarks.create({
    body: { url: "https://docs.oracle.com/en/java/javase/25/", title: "Java 25 documentation" },
  }),
);
for (const b of await api.bookmarks.findAll()) {
  console.log(`${b.title}  ${b.url}`);
}

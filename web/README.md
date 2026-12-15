# zetteldraw web

The web companion: Boox's notebook code compiled to WebAssembly, plus rendering and auth. Setup and endpoints are in the [root README](../README.md#web-companion-web); who owns what is in [ARCHITECTURE.md](../ARCHITECTURE.md).

```bash
npm ci
ZD_SERVER_URL=http://127.0.0.1:8787 npm run dev   # http://localhost:43917
npm test && npm run lint && npm run typecheck
```

| Env | Default | |
| --- | --- | --- |
| `ZD_SERVER_URL` | `http://127.0.0.1:8787` | Sync server, as seen from the Next.js server |
| `NEXT_PUBLIC_GOOGLE_CLIENT_ID` | the Boox web client id | Google sign-in client id (public) |
| `ZD_DEV_ORIGINS` | unset | Extra hosts allowed to open the dev server, comma-separated |

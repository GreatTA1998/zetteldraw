/** Minimal computer Hand off UI — served directly from Cloudflare Worker. */
export function handoffHtml(googleClientId: string): string {
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>Zetteldraw — Hand off</title>
<script src="https://accounts.google.com/gsi/client" async defer></script>
<style>
  :root { color-scheme: light; font-family: "IBM Plex Sans", system-ui, sans-serif; }
  body { margin: 0; min-height: 100vh; background: linear-gradient(160deg,#e8eef5,#f7f3ea 55%,#f0ebe3);
    color: #1a1f24; display: grid; place-items: center; padding: 2rem; }
  main { width: min(28rem,100%); }
  h1 { font-family: "Iowan Old Style", "Palatino Linotype", Palatino, serif; font-size: 2rem; margin: 0 0 .35rem; letter-spacing: -.02em; }
  p { margin: 0 0 1rem; line-height: 1.45; color: #3a4550; }
  .card { background: rgba(255,255,255,.72); border: 1px solid #d5dde6; border-radius: 12px; padding: 1.25rem; backdrop-filter: blur(8px); }
  button { appearance: none; border: 0; border-radius: 8px; padding: .7rem 1rem; font: inherit; cursor: pointer; }
  .primary { background: #1a1f24; color: #f7f3ea; width: 100%; margin-top: .5rem; }
  .primary:disabled { opacity: .4; cursor: not-allowed; }
  .ghost { background: transparent; color: #5a6570; text-decoration: underline; padding: .5rem 0; }
  .note { font-size: .92rem; white-space: pre-wrap; }
  .row { display: flex; gap: .5rem; flex-wrap: wrap; margin-top: .75rem; }
  #err { color: #8b1e1e; min-height: 1.2em; }
</style>
</head>
<body>
<main>
  <h1>Zetteldraw</h1>
  <p>Move the live writer between your Boox and the cloud.</p>
  <div class="card">
    <div id="signin"></div>
    <div id="panel" hidden>
      <p class="note" id="status">…</p>
      <div class="row">
        <button class="primary" id="handoff" disabled>Hand off</button>
        <button class="primary" id="handback" hidden>Hand back to a Boox</button>
      </div>
      <div class="row">
        <button class="ghost" id="lost">I no longer have the old device</button>
        <button class="ghost" id="cancel" hidden>Cancel</button>
        <button class="ghost" id="out">Sign out</button>
      </div>
    </div>
    <p id="err"></p>
  </div>
</main>
<script>
const CLIENT_ID = ${JSON.stringify(googleClientId)};
let token = sessionStorage.getItem('zd1') || '';
const $ = (id) => document.getElementById(id);
function err(m){ $('err').textContent = m || ''; }
async function api(path, method='GET', body){
  const res = await fetch(path, {
    method,
    headers: {
      ...(token ? { authorization: 'Bearer '+token } : {}),
      ...(body ? { 'content-type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
    cache: 'no-store',
  });
  const j = await res.json().catch(()=>({}));
  if (!res.ok) throw new Error(j.message || j.error || ('HTTP '+res.status));
  return j;
}
async function refresh(){
  const w = await api('/web/writer');
  $('status').textContent = w.note;
  $('handoff').hidden = w.state !== 'live';
  $('handoff').disabled = !w.can_hand_off;
  $('handback').hidden = !w.can_hand_back;
  $('lost').hidden = w.state !== 'live' || w.transfer_prepared || w.lost_device_ack;
  $('cancel').hidden = !(w.state === 'handoff_open' || w.can_cancel_cloud || w.transfer_prepared || w.lost_device_ack);
}
async function afterToken(t){
  token = t; sessionStorage.setItem('zd1', t);
  $('signin').hidden = true; $('panel').hidden = false;
  await refresh();
}
window.onload = () => {
  if (token) { afterToken(token).catch(e => err(e.message)); }
  google.accounts.id.initialize({
    client_id: CLIENT_ID,
    callback: async (resp) => {
      try {
        err('');
        const out = await api('/auth/google', 'POST', { id_token: resp.credential, claim: false });
        await afterToken(out.access_token);
      } catch (e) { err(e.message); }
    },
  });
  google.accounts.id.renderButton($('signin'), { theme: 'outline', size: 'large', width: 320 });
  $('handoff').onclick = async () => { try { err(''); await api('/web/writer/hand-off','POST',{}); await refresh(); } catch(e){ err(e.message);} };
  $('handback').onclick = async () => { try { err(''); await api('/web/writer/hand-back','POST',{}); await refresh(); } catch(e){ err(e.message);} };
  $('lost').onclick = async () => {
    if (!confirm('Confirm you no longer have the old Boox?')) return;
    try { err(''); await api('/web/writer/lost-device','POST',{}); await refresh(); } catch(e){ err(e.message);}
  };
  $('cancel').onclick = async () => { try { err(''); await api('/web/writer/cancel','POST',{}); await refresh(); } catch(e){ err(e.message);} };
  $('out').onclick = () => { sessionStorage.removeItem('zd1'); location.reload(); };
};
</script>
</body>
</html>`;
}

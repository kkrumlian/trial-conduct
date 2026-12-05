"""End-to-end test of the Java app's remote MCP endpoint (/mcp) with the official MCP Python SDK client.

Checks, against a running app:
  1. static bearer tokens: MCP_TOKEN sees the blinded tool set, MCP_TOKEN_UNBLINDED sees all 15 tools
  2. blinded results: arms hidden in subject_timeline / adverse_events, unblinding tools refused
  3. the full OAuth flow a Claude or ChatGPT connector runs: discovery, dynamic client registration, the sign-in page,
     PKCE code exchange, then tool calls with the access token, for a blinded and an unblinded user
  4. a blinded user can't get an unblinded token by ticking the box

Run:  python agent/remote_mcp_test.py http://localhost:3999/mcp \
          --token tok-blind --unblinded-token tok-unblind \
          --user cra:cra-pass --unblinded-user admin:admin-pass
Needs: pip install "mcp>=2" (with httpx2). Exits 1 on the first failure.
"""
import argparse, asyncio, json, sys, urllib.parse

import httpx2
from mcp.client.auth import OAuthClientProvider, AuthorizationCodeResult
from mcp.client.session import ClientSession
from mcp.client.streamable_http import streamable_http_client
from mcp.shared.auth import OAuthClientMetadata

UNBLINDING = {"subject_dosing", "drug_accountability", "read_query"}
failures = []


def check(ok, what):
    print(("PASS " if ok else "FAIL ") + what)
    if not ok:
        failures.append(what)


async def session_run(url, http_client, fn):
    async with streamable_http_client(url, http_client=http_client) as (read, write, *_):
        async with ClientSession(read, write) as s:
            init = await s.initialize()
            return await fn(s, init)


def attr(o, new, old):  # mcp 2 uses snake_case names, mcp 1 camelCase
    return getattr(o, new) if hasattr(o, new) else getattr(o, old)


def payload(result):
    return json.loads(result.content[0].text)


async def exercise(s, init, unblinded, label):
    info, version = attr(init, "server_info", "serverInfo"), attr(init, "protocol_version", "protocolVersion")
    check(info.name == "trial-conduct-mcp", f"{label}: initialize -> {info.name} {info.version}, protocol {version}")
    names = {t.name for t in (await s.list_tools()).tools}
    check(len(names) == (15 if unblinded else 12) and (UNBLINDING <= names) == unblinded,
          f"{label}: tools/list has {len(names)} tools, unblinding tools {'present' if unblinded else 'absent'}")
    tl = payload(await s.call_tool("subject_timeline", {"subject": "S01-1001"}))
    arm = tl["subject"]["arm"]
    check((arm != "blinded") == unblinded, f"{label}: subject_timeline arm = {arm}")
    ae = payload(await s.call_tool("adverse_events", {}))
    check((ae["byArm"] != "blinded") == unblinded, f"{label}: adverse_events byArm = {ae['byArm'] if not unblinded else 'by arm counts'}")
    r = await s.call_tool("drug_accountability", {})
    check(attr(r, "is_error", "isError") != unblinded, f"{label}: drug_accountability {'works' if unblinded else 'refused: ' + payload(r)['error'][:60]}")
    rc = payload(await s.call_tool("run_rule_checks", {"rule": "dose-wrong-product"}))
    ex = rc["problems"].get("dose-wrong-product", {}).get("examples", [])
    check(bool(ex) and (("hidden" in ex[0]["detail"]) != unblinded), f"{label}: dose-wrong-product detail = {ex[0]['detail'] if ex else None}")


class Memory:
    def __init__(self):
        self.tokens = self.client = None

    async def get_tokens(self): return self.tokens
    async def set_tokens(self, t): self.tokens = t
    async def get_client_info(self): return self.client
    async def set_client_info(self, c): self.client = c


def oauth_provider(url, user, password, tick_unblinded, captured):
    async def redirect_handler(auth_url):
        # what the person does in the browser: open the sign-in page, enter their password, press "Sign in and allow"
        async with httpx2.AsyncClient() as c:
            page = await c.get(auth_url)
            assert page.status_code == 200 and "Sign in and allow" in page.text, page.text[:300]
            form = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(auth_url).query))
            form.update(username=user, password=password, action="allow")
            if tick_unblinded:
                form["unblinded"] = "on"
            r = await c.post(url.rsplit("/mcp", 1)[0] + "/oauth/authorize", data=form)
            captured["status"] = r.status_code
            if r.status_code == 302:
                captured.update(urllib.parse.parse_qs(urllib.parse.urlsplit(r.headers["location"]).query))
            else:
                captured["page"] = r.text

    async def callback_handler():
        if "code" not in captured:
            raise RuntimeError("sign-in refused: " + str(captured.get("status")))
        return AuthorizationCodeResult(code=captured["code"][0], state=captured.get("state", [None])[0], iss=captured.get("iss", [None])[0])

    meta = OAuthClientMetadata(client_name="remote_mcp_test", redirect_uris=["http://localhost:53682/callback"],
                               grant_types=["authorization_code", "refresh_token"], response_types=["code"],
                               scope="trial.read trial.unblinded" if tick_unblinded else "trial.read")
    return OAuthClientProvider(server_url=url, client_metadata=meta, storage=Memory(),
                               redirect_handler=redirect_handler, callback_handler=callback_handler)


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("url")
    ap.add_argument("--token")
    ap.add_argument("--unblinded-token")
    ap.add_argument("--user", help="blinded user:password")
    ap.add_argument("--unblinded-user", help="unblinded user:password")
    a = ap.parse_args()

    for token, unblinded, label in [(a.token, False, "MCP_TOKEN"), (a.unblinded_token, True, "MCP_TOKEN_UNBLINDED")]:
        if token:
            async with httpx2.AsyncClient(headers={"Authorization": f"Bearer {token}"}, timeout=60) as c:
                await session_run(a.url, c, lambda s, i: exercise(s, i, unblinded, label))

    for cred, tick, unblinded, label in [(a.user, False, False, "OAuth blinded user"), (a.unblinded_user, True, True, "OAuth unblinded user")]:
        if cred:
            user, pw = cred.split(":", 1)
            captured = {}
            async with httpx2.AsyncClient(auth=oauth_provider(a.url, user, pw, tick, captured), timeout=60) as c:
                await session_run(a.url, c, lambda s, i: exercise(s, i, unblinded, label))

    if a.user:  # a blinded user who ticks "include unblinded tools" is refused at the sign-in page
        user, pw = a.user.split(":", 1)
        captured = {}
        try:
            async with httpx2.AsyncClient(auth=oauth_provider(a.url, user, pw, True, captured), timeout=60) as c:
                await session_run(a.url, c, lambda s, i: s.list_tools())
            check(False, "blinded user asking for unblinded access is refused")
        except BaseException:
            check(captured.get("status") == 401 and "blinded access" in captured.get("page", ""), "blinded user asking for unblinded access is refused")

    print(f"\n{len(failures)} failures" if failures else "\nall passed")
    sys.exit(1 if failures else 0)


asyncio.run(main())

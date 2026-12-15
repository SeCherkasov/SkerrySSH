const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const source = fs.readFileSync('server/src/main/resources/web/assets/api.js', 'utf8');
function tabs() {
  const channels = [];
  const sent = [];
  class BroadcastChannel {
    constructor(name) { this.name = name; channels.push(this); }
    postMessage(data) {
      sent.push(data);
      channels.filter(c => c !== this && c.name === this.name).forEach(c => c.onmessage({ data }));
    }
  }
  function tab(accountId) {
    const storage = new Map([['skerry.web.session', JSON.stringify({ accountId, accessToken: 'secret-access', refreshToken: 'secret-refresh' })]]);
    const context = vm.createContext({ BroadcastChannel, console, sessionStorage: {
      getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value), removeItem: key => storage.delete(key),
    }});
    vm.runInContext(source, context);
    return { run: code => vm.runInContext(code, context), context };
  }
  return { tab, sent };
}
test('signout clears same account tabs without sharing tokens or clearing other accounts', () => {
  const { tab, sent } = tabs();
  const first = tab('alice'), second = tab('alice'), other = tab('bob');
  second.run('globalThis.signedOut = 0; setSignedOutHandler(() => signedOut++)');
  first.run('signOutAccount()');
  assert.equal(first.run('hasAccountSession()'), false);
  assert.equal(second.run('hasAccountSession()'), false);
  assert.equal(second.run('signedOut'), 1);
  assert.equal(other.run('accountId()'), 'bob');
  assert.equal(JSON.stringify(sent).includes('secret'), false);
});
test('refresh completion cannot restore a session cleared in another tab', async () => {
  const { tab } = tabs();
  const first = tab('alice'), second = tab('alice');
  let complete;
  second.context.fetch = () => new Promise(resolve => { complete = resolve; });
  const refresh = second.run('refreshSession()');
  first.run('signOutAccount()');
  complete({ status: 200, ok: true, json: async () => ({ accessToken: 'new', refreshToken: 'new' }) });
  assert.equal(await refresh, false);
  assert.equal(second.run('hasAccountSession()'), false);
});
test('an old unauthorized request cannot clear a newly signed in different account', async () => {
  const { tab } = tabs();
  const browser = tab('alice');
  let complete;
  browser.context.fetch = () => new Promise(resolve => { complete = resolve; });
  const pending = browser.run('authGet("/account/devices")');
  browser.run('storeSession({ accountId: "bob", accessToken: "bob-access", refreshToken: "bob-refresh" })');
  complete({ status: 401 });
  await assert.rejects(pending);
  assert.equal(browser.run('accountId()'), 'bob');
});
test('signout during response parsing cannot deliver account data', async () => {
  const { tab } = tabs();
  const browser = tab('alice');
  let complete;
  browser.context.fetch = async () => ({ status: 200, ok: true, json: () => new Promise(resolve => { complete = resolve; }) });
  const pending = browser.run('authGet("/account/devices")');
  await new Promise(resolve => setImmediate(resolve));
  browser.run('signOutAccount()');
  complete({ private: 'metadata' });
  await assert.rejects(pending);
});
test('an old refresh cannot clear a new session for the same account', async () => {
  const { tab } = tabs();
  const browser = tab('alice');
  let complete;
  browser.context.fetch = async path => path === '/auth/refresh'
    ? new Promise(resolve => { complete = resolve; }) : { status: 401 };
  const pending = browser.run('authGet("/account/devices")');
  await new Promise(resolve => setImmediate(resolve));
  browser.run('storeSession({ accountId: "alice", accessToken: "new-login", refreshToken: "new-login" })');
  complete({ status: 401 });
  await assert.rejects(pending);
  assert.equal(browser.run('hasAccountSession()'), true);
});

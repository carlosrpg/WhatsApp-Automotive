// car.js against the stand-in page's modules, with just enough of a browser: node --test tools/car.test.mjs
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const read = (p) => readFileSync(new URL(p, import.meta.url), "utf8");

/** A page with the stand-in's script loaded, then car.js; [ask] sends it a command as the app would. */
function page({ without = [], signedIn = true, browser = {} } = {}) {
    const listeners = {};
    const out = [];
    const element = () => ({ attrs: {}, style: {}, innerHTML: "", setAttribute(k, v) { this.attrs[k] = v; }, getAttribute(k) { return this.attrs[k] ?? null; }, removeAttribute(k) { delete this.attrs[k]; }, querySelector: () => null, addEventListener() { } });
    const side = element();
    const document = {
        documentElement: element(), head: element(), createElement: element,
        getElementById: (id) => (id === "side" && signedIn ? side : null), querySelector: () => null,
        addEventListener: (n, f) => (listeners[n] ||= []).push(f),
        dispatchEvent: (e) => { if (e.type === "car-out") out.push(JSON.parse(e.detail)); (listeners[e.type] || []).forEach((f) => f(e)); },
    };
    const quiet = element();
    const context = { document, console, URLSearchParams, btoa, AbortController, location: { search: "?test", protocol: "test:" }, innerWidth: 700, __test: true,
        setTimeout: (f, ms) => setTimeout(f, Math.min(ms, 5)).unref?.(), setInterval() { }, addEventListener() { },
        MutationObserver: class { observe() { } }, CustomEvent: class { constructor(type, o) { this.type = type; this.detail = o.detail; } }, KeyboardEvent: class { constructor(type) { this.type = type; } }, ...browser };
    context.window = context;
    vm.createContext(context);
    // Time can be made to pass: later(ms).
    vm.runInContext("{ const real = Date.now.bind(Date); let passed = 0; Date.now = () => real() + passed; globalThis.later = (ms) => { passed += ms; }; }", context);
    document.querySelector = (s) => (s === "#app > div" ? { ...quiet, querySelector: () => null } : null);
    vm.runInContext(read("fake-whatsapp/index.html").match(/<script>([\s\S]*)<\/script>/)[1].replace("else setTimeout(() => fake.signIn(), 300)", "else fake.loaded = true"), context);
    document.querySelector = (s) => (s === "canvas" && !signedIn ? quiet : null); // the code to scan
    without.forEach((m) => delete context.fake.modules[m]);
    vm.runInContext(read("../app/src/main/assets/extension/car.js"), context);
    let id = 0;
    const ask = async (cmd, args = {}) => {
        const mine = ++id;
        document.dispatchEvent({ type: "car-in", detail: JSON.stringify({ cmd, id: mine, ...args }) });
        for (let i = 0; i < 200; i++) { const r = out.find((m) => m.event === "reply" && m.id === mine); if (r) return r; await new Promise((f) => setTimeout(f, 5)); }
        throw new Error("no reply to " + cmd);
    };
    return { fake: context.fake, out, ask, settle: () => new Promise((f) => setTimeout(f, 40)), later: context.later, signIn() { signedIn = true; } };
}

const names = (r) => Array.from(r.result.found, (f) => f.name);

test("announces what a person wrote, and nothing else", async () => {
    const p = page();
    await p.ask("hello");
    p.fake.receive("ana", "oi");
    p.fake.receive("family", "jantar?");
    p.fake.receive("joao", "BASE64THUMB", { type: "image", caption: "olha" });
    p.fake.receive("work", "muted");
    p.fake.chats.mariana.locked = true;
    p.fake.receive("mariana", "behind the chat lock");
    p.fake.receive("ana", "old", { t: 1000 });
    p.fake.receive("ana", "history", { isNewMsg: false });
    p.fake.receive("ana", "", { type: "e2e_notification" });
    p.fake.message(p.fake.chats.ana, "mine", { mine: true });
    await p.settle();
    const got = p.out.filter((m) => m.event === "message" && !m.silent);
    assert.deepEqual(got.map((m) => [m.name, m.sender, m.text, m.group]), [["Ana Souza", "Ana Souza", "oi", false], ["Família", "João Pereira", "jantar?", true], ["João Pereira", "João Pereira", "olha", false]]);
});

test("announces at once, however long the picture takes", async () => {
    const p = page();
    await p.ask("hello");
    let arrive;
    p.fake.modules.WAWebContactProfilePicThumbBridge.requestProfilePicFromServer = () => new Promise((done) => { arrive = done; });
    p.fake.receive("ana", "oi");
    await Promise.resolve();
    assert.equal(p.out.filter((m) => m.event === "message").length, 1); // not one timer later
    arrive({ eurl: "https://pps.whatsapp.net/x" });
    await Promise.resolve(); await new Promise((f) => setImmediate(f));
    assert.equal(p.out.find((m) => m.event === "picture").chat, "5511911111111@c.us");
});

test("a muted group stays silent, with WhatsApp's rules or without them, unless they say otherwise", async () => {
    for (const without of [[], ["WAWebNotificationHelpers"]]) {
        const p = page({ without });
        await p.ask("hello");
        p.fake.receive("work", "chatter");
        p.fake.chats.family.archive = true;
        p.fake.receive("family", "archived");
        await p.settle();
        const told = () => p.out.filter((m) => m.event === "message");
        // The muted group's message is told as silent, to be shown without a sound; the archived one not at all.
        assert.deepEqual(told().map((m) => [m.text, m.silent]), [["chatter", true]]);
        // WhatsApp lets a mention through a muted group.
        p.fake.receive("work", "@you", { mentionsMe: true });
        await p.settle();
        assert.equal(told().filter((m) => !m.silent).length, without.length ? 0 : 1);
    }
});

test("mutes a conversation for eight hours, and it then keeps quiet", async () => {
    const p = page();
    await p.ask("hello");
    const before = Math.floor(Date.now() / 1000);
    assert.equal((await p.ask("mute", { chat: "5511911111111@c.us" })).ok, true);
    const until = p.fake.chats.ana.mute.expiration;
    assert.ok(until >= before + 8 * 3600 - 5 && until <= before + 8 * 3600 + 5);
    p.fake.receive("ana", "still there?");
    await p.settle();
    assert.equal(p.out.filter((m) => m.event === "message").length, 0);
});

test("says which conversations can be muted: not one muted already, nor a group this person has left", async () => {
    const p = page();
    await p.ask("hello");
    p.fake.chats.family.left = true;
    p.fake.receive("ana", "oi");
    p.fake.receive("family", "bye");
    p.fake.receive("work", "@you", { mentionsMe: true });
    await p.settle();
    const can = (list) => Object.fromEntries(list.map((m) => [m.name, m.canMute]));
    const all = { "Ana Souza": true, "Família": false, "Trabalho": false };
    assert.deepEqual(can(p.out.filter((m) => m.event === "message")), all);
    assert.deepEqual(can((await p.ask("unread", { maxAge: 600 })).result.messages), all); // what was missed says it too
    delete p.fake.modules.WAWebMuteUtils; // changed under us: offered as before
    p.fake.receive("family", "again");
    await p.settle();
    assert.equal(p.out.filter((m) => m.event === "message").at(-1).canMute, true);
});

test("announces an encrypted message once it can be read", async () => {
    const p = page();
    await p.ask("hello");
    const m = p.fake.receive("ana", "", { type: "ciphertext" });
    await p.settle();
    assert.equal(p.out.filter((e) => e.event === "message").length, 0);
    Object.assign(m, { type: "chat", body: "oi" });
    m.fire("change:type");
    await p.settle();
    assert.equal(p.out.find((e) => e.event === "message").text, "oi");
});

test("finds people by name, without accents, best match only", async () => {
    const p = page();
    assert.deepEqual(names(await p.ask("find", { to: "joao" })), ["João Pereira"]);
    assert.deepEqual(names(await p.ask("find", { to: "Ana" })), ["Ana Souza", "Ana Paula"]); // never Mariana
    assert.deepEqual(names(await p.ask("find", { to: "ana paula" })), ["Ana Paula"]);
    assert.deepEqual(names(await p.ask("find", { to: "stranger" })), []); // seen in a group, not a contact
    assert.deepEqual(names(await p.ask("find", { to: "" })), []);
});

test("finds a name said with other linking words or in another order", async () => {
    const p = page();
    p.fake.modules.WAWebCollections.Contact.items.push({ id: { _serialized: "5511977777777@c.us" }, name: "José Anchieta Trabalho" });
    assert.deepEqual(names(await p.ask("find", { to: "José de Anchieta" })), ["José Anchieta Trabalho"]);
    assert.deepEqual(names(await p.ask("find", { to: "Anchieta José" })), ["José Anchieta Trabalho"]);
    assert.deepEqual(names(await p.ask("find", { to: "de" })), []);
});

test("lists everybody by name, the latest chats first, and nobody behind the chat lock", async () => {
    const p = page();
    const { ana, mariana } = p.fake.chats;
    Object.assign(p.fake.chats.joao, { formattedTitle: "+55 11 93333-3333", contact: { pushname: "José de Anchieta" }, t: ana.t + 5 });
    p.fake.modules.WAWebCollections.Contact.items.find((c) => c.name === "João Pereira").name = undefined;
    mariana.locked = true;
    const all = (await p.ask("contacts")).result.contacts;
    assert.deepEqual(Array.from(all.slice(0, 2), (f) => [f.id, f.name]), [["5511933333333@c.us", "José de Anchieta"], ["5511911111111@c.us", "Ana Souza"]]);
    assert.equal(all.some((f) => f.name === "Mariana Lima"), false);
    assert.equal(all.filter((f) => f.name === "Ana Souza").length, 1);
    assert.equal(all.at(-1).name, "Ana Paula"); // in the address book, no chat yet
    assert.equal((await p.ask("contacts", { limit: 3 })).result.contacts.length, 3);
    assert.equal((await p.ask("find", { to: "Zacarias" })).result.looked, "chats 19, contacts 5, saved 3");
});

test("finds a number only when it is on WhatsApp", async () => {
    const p = page();
    assert.equal((await p.ask("find", { to: "+55 (11) 93333-3333" })).result.found[0].id, "5511933333333@c.us");
    assert.deepEqual(names(await p.ask("find", { to: "4412345678" })), []);
});

test("sends, and reads the conversation back", async () => {
    const p = page();
    p.fake.receive("ana", "cadê você?");
    assert.equal((await p.ask("send", { chat: "5511911111111@c.us", text: "chegando" })).result.name, "Ana Souza");
    assert.deepEqual(JSON.parse(JSON.stringify(p.fake.sent)), [{ to: "5511911111111@c.us", text: "chegando" }]);
    const r = await p.ask("messages", { chat: "5511911111111@c.us", limit: 5 });
    assert.deepEqual(r.result.messages.map((m) => [m.mine, m.text]), [[false, "cadê você?"], [true, "chegando"]]);
});

test("tells when a conversation was read elsewhere", async () => {
    const p = page();
    await p.ask("hello");
    p.fake.receive("ana", "oi");
    await p.ask("read", { chat: "5511911111111@c.us" });
    assert.equal(p.out.find((e) => e.event === "read").chat, "5511911111111@c.us");
});

test("says so when WhatsApp's modules are gone", async () => {
    const p = page({ without: ["WAWebCollections"] });
    await p.ask("hello");
    const state = p.out.find((e) => e.event === "state");
    assert.equal(state.state, "limited");
    assert.deepEqual(state.missing, ["WAWebCollections"]);
    assert.equal((await p.ask("chats")).ok, false);
    assert.equal((await p.ask("constructor")).error, "unknown_command");
});

test("lists what is unread and would have been announced, however it got lost", async () => {
    const p = page();
    const now = Math.floor(Date.now() / 1000);
    p.fake.receive("ana", "read already", { t: now - 50 });
    await p.ask("read", { chat: "5511911111111@c.us" });
    p.fake.receive("ana", "oi", { t: now - 40 });
    p.fake.receive("family", "jantar?", { t: now - 30 });
    p.fake.receive("work", "muted");
    p.fake.receive("joao", "before the drive", { t: now - 5000 });
    p.fake.receive("joao", "", { type: "e2e_notification" });
    p.fake.chats.mariana.locked = true;
    p.fake.receive("mariana", "behind the chat lock");
    const r = await p.ask("unread", { maxAge: 1000 });
    assert.deepEqual(Array.from(r.result.messages, (m) => m.text), ["oi", "jantar?"]);
    assert.ok(r.result.messages.every((m) => m.id));
    // One chat that cannot be read does not hide the others.
    p.fake.chats.family.msgs.getModelsArray = () => { throw new Error("changed"); };
    assert.deepEqual(Array.from((await p.ask("unread", { maxAge: 1000 })).result.messages, (m) => m.text), ["oi"]);
});

test("goes by WhatsApp's clock, not the car's", async () => {
    const p = page();
    await p.ask("hello");
    p.fake.clockAhead(3600); // the car an hour ahead: what is sent now carries a time an hour back
    p.fake.receive("ana", "oi");
    await p.settle();
    assert.ok(p.out.find((m) => m.event === "message").age < 5);
    const r = await p.ask("unread", { maxAge: 60 });
    assert.equal(r.result.messages.length, 1);
    assert.ok(Math.abs(r.result.now - (Date.now() / 1000 - 3600)) < 5);
});

test("WhatsApp's rules failing silences the muted and nobody else", async () => {
    const p = page();
    await p.ask("hello");
    p.fake.modules.WAWebNotificationHelpers.isMutedAndNotMentioned = () => { throw new Error("changed"); };
    p.fake.receive("ana", "oi");
    p.fake.receive("work", "chatter");
    p.fake.chats.joao.mute.expiration = -1;
    p.fake.receive("joao", "muted person");
    await p.settle();
    assert.deepEqual(p.out.filter((m) => m.event === "message").map((m) => [m.text, m.silent]), [["oi", false], ["chatter", true]]);
    assert.deepEqual(p.out.filter((m) => m.event === "quiet").map((m) => m.why), ["muted"]);
});

test("a sign-in made just now announces nothing until its mutes have had time to come", async () => {
    const p = page({ signedIn: false });
    await p.ask("hello");
    assert.equal(p.out.find((m) => m.event === "state").state, "login");
    p.signIn();
    await p.ask("hello");
    p.fake.receive("ana", "oi");
    await p.settle();
    assert.equal(p.out.filter((m) => m.event === "message").length, 0);
    assert.equal(p.out.find((m) => m.event === "quiet").why, "settling");
    assert.equal((await p.ask("unread", { maxAge: 600 })).result.messages.length, 0);
    p.later(91_000);
    assert.deepEqual(Array.from((await p.ask("unread", { maxAge: 600 })).result.messages, (m) => m.text), ["oi"]);
});

test("hands over a voice message's sound, and only a voice message's", async () => {
    const p = page();
    const voice = p.fake.receive("ana", "", { type: "ptt", mediaKey: "k", mimetype: "audio/wav" });
    const text = p.fake.receive("ana", "oi");
    const r = await p.ask("voice", { chat: "5511911111111@c.us", message: voice.id._serialized });
    assert.equal(r.result.mime, "audio/wav");
    assert.equal(Buffer.from(r.result.audio, "base64").subarray(0, 4).toString(), "RIFF");
    assert.equal((await p.ask("voice", { chat: "5511911111111@c.us", message: text.id._serialized })).error, "no_voice");
    assert.equal((await p.ask("voice", { chat: "5511922222222@c.us", message: voice.id._serialized })).error, "no_voice"); // another chat's
});

test("hands a voice message to the app to play, and says when it moves or stops", async () => {
    const src = read("../app/src/main/assets/extension/car.js");
    const out = [];
    class HTMLMediaElement {
        constructor() { this.on = {}; this.paused = true; this.muted = false; this.currentTime = 0; this.playbackRate = 1; this.src = "blob:one"; }
        addEventListener(n, f) { this.on[n] = f; }
        play() { this.paused = false; return "played"; }
    }
    class HTMLAudioElement extends HTMLMediaElement { }
    let fetched = 0, refuse = false;
    const fetch = async () => { if (refuse) throw new Error("no"); fetched++; return { arrayBuffer: async () => new Uint8Array([1, 2, 3]).buffer }; };
    const hook = src.slice(src.indexOf('if (typeof HTMLAudioElement !== "undefined") {'), src.indexOf("// WhatsApp puts the cursor in a text box by itself"));
    vm.runInNewContext(hook, { HTMLMediaElement, HTMLAudioElement, fetch, btoa, Uint8Array, inCall: false, post: (m) => out.push({ ...m }) });
    const wait = () => new Promise((f) => setTimeout(f, 10));
    const a = new HTMLAudioElement();
    assert.equal(a.play(), "played");
    await wait();
    assert.equal(a.muted, true);
    assert.deepEqual(out.map((m) => m.what), ["load", "play"]);
    assert.equal(out[0].audio, "AQID");
    assert.equal(out[1].start, true); // the chime comes first
    // Sought, then played faster: the app follows; the sound is not sent twice.
    a.currentTime = 4; a.on.seeked({ target: a });
    a.playbackRate = 1.5; a.on.ratechange({ target: a });
    assert.deepEqual(out.slice(2).map((m) => [m.at, m.rate]), [[4, 1], [4, 1.5]]);
    assert.deepEqual(out.slice(2).map((m) => m.start), [false, false]);
    // An event from before play(), arriving late, stops nothing: the element is playing.
    a.on.pause({ target: a }); a.on.emptied({ target: a });
    assert.equal(out.length, 4);
    a.paused = true; a.on.pause({ target: a });
    assert.equal(out.at(-1).what, "stop");
    a.play(); await wait();
    assert.equal(fetched, 1);
    assert.equal(out.at(-1).start, false); // it goes on from second 4
    // At its end the app is left to finish the sound.
    a.paused = a.ended = true; a.on.pause({ target: a }); a.on.ended({ target: a });
    assert.equal(out.at(-1).what, "play");
    // A video stays the page's own, and a sound that can't be fetched plays in the page as before.
    const v = new HTMLMediaElement(); v.play(); await wait();
    assert.equal(v.muted, false);
    refuse = true;
    const b = new HTMLAudioElement(); b.src = "blob:two"; b.play(); await wait();
    assert.equal(b.muted, false);
});

/** The databases a page keeps, as {database: {table: Map}}, with as much of the browser's way to them as car.js uses. Keys in the order they were put in. */
function databases(all) {
    const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
    const answer = (value) => { const r = {}; setTimeout(() => r.onsuccess(), 0); r.result = value; return r; };
    const within = (rows, range) => {
        const keys = [...rows.keys()];
        if (!range) return keys;
        const from = keys.findIndex((k) => same(k, range.from)), to = range.to === undefined ? keys.length - 1 : keys.findIndex((k) => same(k, range.to));
        return keys.slice(range.after ? from + 1 : from, to + 1);
    };
    const table = (rows) => ({
        getAllKeys: (range, n) => answer(within(rows, range).slice(0, n)),
        getAll: (range, n) => answer(within(rows, range).slice(0, n).map((k) => rows.get(k))),
        delete(key) { (key && key.from !== undefined ? within(rows, key) : [...rows.keys()].filter((k) => same(k, key))).forEach((k) => rows.delete(k)); },
    });
    return {
        IDBKeyRange: { lowerBound: (from, after) => ({ from, after }), bound: (from, to) => ({ from, to }) },
        indexedDB: {
            databases: async () => Object.keys(all).map((name) => ({ name })),
            open: (name) => answer({
                objectStoreNames: { contains: (t) => t in all[name] }, close() { },
                transaction() { const work = { objectStore: (t) => table(all[name][t]) }; setTimeout(() => work.oncomplete && work.oncomplete(), 1); return work; },
            }),
        },
    };
}

test("keeps the newest messages of each chat, and what is unread, starred or pinned", async () => {
    const at = Math.floor(Date.now() / 1000), day = 86400;
    const message = new Map(), info = new Map(), reactions = new Map(), index = new Map(), media = new Map([["m", { size: 10 }]]);
    const add = (chat, n, t, more = {}) => {
        const id = `false_${chat}_${n}`;
        message.set(id, { id, t, ...more });
        info.set([id, "me"], { msgKey: id });
        reactions.set([id, "ana"], { parentMsgKey: id, msgKey: "r" + n });
        index.set(index.size, {});
    };
    for (let i = 0; i < 1200; i++) add("busy@g.us", i, at - day - i, i === 900 ? { isStarred: 1 } : {}); // more than one batch
    for (let i = 0; i < 40; i++) add("old@c.us", i, at - 60 * day - i);
    for (let i = 0; i < 100; i++) add("unread@c.us", i, at - day - i);
    for (let i = 0; i < 80; i++) add("now@c.us", i, at - i); // all of the last hour
    const all = {
        "model-storage": {
            message, "message-info": info, reactions, "pinned-messages": new Map([["p", { parentMsgKey: "false_old@c.us_30" }]]),
            chat: new Map([["busy@g.us", { unreadCount: 0 }], ["unread@c.us", { unreadCount: 70 }], ["old@c.us", { unreadCount: -1 }]]),
        },
        "fts-storage": { "fts-v3-index": index, manifest: new Map([["m", { isFullIndexingComplete: 1 }]]) },
        "lru-media-storage-idb": { "lru-media-meta-info": media },
        "signal-storage": { "session-store": new Map([["s", {}]]) },
    };
    const saved = new Map([["m", 1]]);
    const p = page({ browser: { ...databases(all), caches: { has: async () => true, open: async () => ({ keys: async () => [...saved.keys()], delete: async (k) => saved.delete(k) }) } } });
    const trim = async (args) => {
        const before = p.out.filter((m) => m.event === "trimmed").length;
        assert.equal((await p.ask("trim", args)).ok, true);
        for (let i = 0; i < 400; i++) { const done = p.out.filter((m) => m.event === "trimmed"); if (done.length > before) return done.at(-1); await new Promise((f) => setTimeout(f, 10)); }
        throw new Error("never done");
    };
    const told = await trim({ all: false });
    assert.equal(told.error, undefined);
    const left = (chat) => [...message.keys()].filter((k) => k.includes(chat)).length;
    assert.deepEqual([left("busy"), left("old"), left("unread"), left("now")], [51, 6, 75, 80]);
    assert.ok(message.has("false_busy@g.us_0") && message.has("false_busy@g.us_900") && message.has("false_old@c.us_30"));
    assert.equal(info.size, message.size);
    assert.equal(reactions.size, message.size);
    assert.equal(told.gone, 1420 - message.size);
    assert.equal(told.kept, message.size);
    // The index is emptied, and still counts as complete; the keys of the sign-in are as they were; a little media may stay.
    assert.equal(index.size, 0);
    assert.equal(all["fts-storage"].manifest.size, 1);
    assert.equal(all["signal-storage"]["session-store"].size, 1);
    assert.equal(saved.size, 1);
    // Again there is nothing to do, but for the media when all of it is to go.
    assert.equal((await trim({ all: true })).gone, 0);
    assert.equal(saved.size + media.size, 0);
});

test("a part of WhatsApp's storage that changed holds up only itself", async () => {
    const index = new Map([[1, {}]]);
    const p = page({ browser: databases({ "model-storage": { renamed: new Map() }, "fts-storage": { "fts-v3-index": index } }) });
    await p.ask("trim", { all: false });
    for (let i = 0; i < 100 && !p.out.some((m) => m.event === "trimmed"); i++) await new Promise((f) => setTimeout(f, 10));
    assert.equal(p.out.find((m) => m.event === "trimmed").error, "no_messages");
    assert.equal(index.size, 0);
});

test("a call goes to the person asked for, is told of, and ends", async () => {
    const p = page();
    await p.ask("hello");
    const told = () => p.out.filter((m) => m.event === "call").map((m) => [m.state, m.name]);
    assert.equal((await p.ask("call", { chat: "5511911111111@c.us" })).result.name, "Ana Souza");
    // Voice, never video; and WhatsApp's own question skipped, as the driver has said yes.
    assert.deepEqual({ ...p.fake.calls.placed[0] }, { to: "5511911111111@c.us", video: false, entryTrust: "user_gesture" });
    assert.deepEqual(told(), [["calling", "Ana Souza"]]);
    assert.equal((await p.ask("call", { chat: "5511933333333@c.us" })).error, "in_call");
    await p.ask("hangup");
    assert.equal(p.fake.calls.ended, 2);
    assert.deepEqual(told().at(-1), ["", ""]);
    assert.equal(p.fake.calls.placed.length, 1);
});

test("no call where WhatsApp has none, and none left half made", async () => {
    const p = page();
    p.fake.chats.joao.business = true;
    assert.equal((await p.ask("call", { chat: "5511933333333@c.us" })).error, "cannot_call");
    assert.equal((await p.ask("call", { chat: "12036300000000@g.us" })).error, "cannot_call");
    p.fake.modules.WAWebVoipStartCall.startWAWebVoipCall = async () => { p.fake.calls.pendingOutgoingCall = {}; return false; };
    assert.equal((await p.ask("call", { chat: "5511911111111@c.us" })).error, "not_started");
    assert.equal(p.fake.calls.pendingOutgoingCall, null);
    p.fake.modules.WAWebVoipGatingUtils.isCallingEnabled = () => false;
    assert.equal((await p.ask("call", { chat: "5511911111111@c.us" })).error, "no_calls");
    assert.equal((await page({ without: ["WAWebVoipStartCall"] }).ask("call", { chat: "5511911111111@c.us" })).error, "no_calls");
    assert.equal(p.fake.calls.placed.length, 0);
});

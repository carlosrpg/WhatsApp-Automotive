// Runs among WhatsApp Web's own scripts: watches for new messages, answers the app's requests, and keeps two
// attributes on <html> that car.css lays the page out by. It never touches the page's own elements while it loads:
// WhatsApp's database breaks when they change under it. WhatsApp's internals are reached through its module loader;
// the module names are not a public API, so each use can fail on its own and says which one did (see "missing").
(() => {
    "use strict";

    const NARROW_PX = 900; // below this the list and the conversation do not fit side by side
    const FRESH_S = 15 * 60; // older than this before the page opened is never announced; the app narrows it to when the phone connected
    // shortcut: a fixed wait, as nothing tells when a new sign-in's settings have all arrived; listen for WhatsApp's own end of that sync if a muted chat still gets through.
    const SETTLE_MS = 90 * 1000;
    const opened = Date.now();
    const root = document.documentElement;

    const post = (msg) => document.dispatchEvent(new CustomEvent("car-out", { detail: JSON.stringify(msg) }));
    const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
    const within = (promise, ms) => Promise.race([promise, sleep(ms).then(() => undefined)]);

    // --- WhatsApp's modules ---------------------------------------------------------------------------------------

    const missing = new Set();

    function mod(name) {
        try {
            const m = window.require(name);
            if (m) { missing.delete(name); return m; }
        } catch (e) { /* not loaded, or renamed */ }
        missing.add(name);
        return null;
    }

    const store = () => mod("WAWebCollections");

    /** The time by WhatsApp's clock, in seconds, the one a message's own time is told by: the car's can be minutes off. */
    function now() {
        try { return mod("WATimeUtils").unixTime(); } catch (e) { return Math.floor(Date.now() / 1000); }
    }
    const idOf = (wid) => (wid && (wid._serialized || wid.$1 || String(wid))) || "";
    const isPerson = (id) => /@(c\.us|lid|g\.us)$/.test(id); // not status updates, channels or broadcasts

    function chatName(chat) {
        return chat.formattedTitle || chat.name || contactName(chat.contact) || idOf(chat.id).split("@")[0];
    }

    function contactName(c) {
        return (c && (c.name || c.shortName || c.verifiedName || c.pushname || c.formattedName)) || "";
    }

    function senderName(msg) {
        const wid = msg.author || msg.from;
        return contactName(store().Contact.get(wid)) || msg.notifyName || idOf(wid).split("@")[0];
    }

    /** A media message's body is its thumbnail: only its caption is text. */
    const textOf = (msg) => (msg.type === "chat" ? msg.body : msg.caption) || "";

    /**
     * Whether WhatsApp itself would keep quiet about [msg], by its own rules: the chat is muted (in a group, unless the
     * message mentions or answers this person), "@all" is muted, the chat is archived, or the person switched group or
     * message notifications off in WhatsApp Web's settings.
     */
    function silenced(msg, chat) {
        try {
            const rules = mod("WAWebNotificationHelpers");
            if (rules.isMutedAndNotMentioned(msg) || rules.isMentionAllMutedForMsg(msg) || rules.isArchivedAndNotMentioned(msg)) return true;
            const permission = mod("WAWebNotificationPermission");
            return !!permission && permission.isNotificationPermissionGranted() && !rules.shouldEnableNotificationGranular(chat);
        } catch (e) { // gone, or changed under us: the chat's own mute, without the exceptions. Never an error that would silence every chat.
            return muted(chat) || !!chat.archive;
        }
    }

    /** Put behind WhatsApp's own chat lock: never announced, listed or read out. */
    const locked = (chat) => { try { return !!mod("WAWebChatGetters").getIsLocked(chat); } catch (e) { return false; } };

    const SPOKEN = new Set(["chat", "image", "video", "gif", "ptt", "audio", "document", "sticker", "location",
        "vcard", "multi_vcard", "poll_creation"]);

    const VOICE = new Set(["ptt", "audio"]);
    const MAX_VOICE_BYTES = 500 * 1024;
    // WhatsApp times its downloads with an object it will not go without: this one takes any call and notes nothing.
    const untimed = new Proxy({}, { get: (_, name) => (name === "then" ? undefined : () => untimed) });

    /** The sound of voice message [msg]: by WhatsApp's own download, whose demands change with its releases, else fetched and opened here. */
    async function soundOf(msg) {
        let refused;
        try {
            const dm = mod("WAWebDownloadManager");
            if (!dm) throw new Error("no_download");
            return new Uint8Array(await dm.downloadManager.downloadAndMaybeDecrypt({
                directPath: msg.directPath, encFilehash: msg.encFilehash, filehash: msg.filehash, mediaKey: msg.mediaKey,
                mediaKeyTimestamp: msg.mediaKeyTimestamp, type: msg.type, mimetype: msg.mimetype, signal: new AbortController().signal, downloadQpl: untimed,
            }));
        } catch (e) { refused = e; }
        try {
            return await openedHere(msg);
        } catch (e) { throw new Error(`${refused.message}; by hand: ${e.message}`); }
    }

    /** WhatsApp's media files are encrypted (AES-CBC, ten bytes of signature at the end) with keys drawn from the message's own. */
    async function openedHere(msg) {
        const bytes = (b64) => Uint8Array.from(atob(b64), (c) => c.charCodeAt(0));
        const answer = await fetch(`https://mmg.whatsapp.net${msg.directPath}`);
        if (!answer.ok) throw new Error(`http ${answer.status}`);
        const file = new Uint8Array(await answer.arrayBuffer());
        const own = await crypto.subtle.importKey("raw", bytes(msg.mediaKey), "HKDF", false, ["deriveBits"]);
        const info = new TextEncoder().encode("WhatsApp Audio Keys");
        const keys = new Uint8Array(await crypto.subtle.deriveBits({ name: "HKDF", hash: "SHA-256", salt: new Uint8Array(32), info }, own, 112 * 8));
        const key = await crypto.subtle.importKey("raw", keys.slice(16, 48), "AES-CBC", false, ["decrypt"]);
        const sound = await crypto.subtle.decrypt({ name: "AES-CBC", iv: keys.slice(0, 16) }, key, file.slice(0, -10));
        // The message says what its sound must hash to: nothing else is played.
        const hash = btoa(String.fromCharCode(...new Uint8Array(await crypto.subtle.digest("SHA-256", sound))));
        if (msg.filehash && hash !== msg.filehash) throw new Error("not the message's sound");
        return new Uint8Array(sound);
    }

    function messageOf(msg) {
        const chat = store().Chat.get(msg.id.remote);
        const group = /@g\.us$/.test(idOf(msg.id.remote));
        return {
            id: idOf(msg.id), chat: idOf(msg.id.remote), name: chat ? chatName(chat) : senderName(msg), group: group,
            sender: msg.id.fromMe ? "" : senderName(msg), mine: !!msg.id.fromMe, type: msg.type, text: textOf(msg), time: msg.t || 0,
            age: now() - (msg.t || 0), // by the one clock, so the app need not compare WhatsApp's with the car's
            canMute: canMute(chat),
        };
    }

    /** Muted until a time, or (-1) for good. */
    function muted(chat) {
        const until = (chat && chat.mute && chat.mute.expiration) || 0;
        return until < 0 || until > Date.now() / 1000;
    }

    /** Whether muting [chat] would do anything: not muted yet, and WhatsApp allows it (not for one's own chat, or a group one has left). */
    function canMute(chat) {
        if (muted(chat)) return false;
        try { return mod("WAWebMuteUtils").canMute(chat); } catch (e) { return true; } // gone, or changed under us: most chats can be
    }

    async function pictureOf(chat) {
        const bridge = mod("WAWebContactProfilePicThumbBridge");
        if (!bridge) return null;
        try {
            const pic = await within(bridge.requestProfilePicFromServer(chat), 3000);
            return (pic && pic.eurl) || null;
        } catch (e) { return null; } // none, or hidden from this account
    }

    // --- what the app is told -------------------------------------------------------------------------------------

    let settling = 0; // until when a sign-in made just now is still fetching its settings: the chats come first, their mutes after

    async function announce(msg) {
        const id = idOf(msg.id.remote);
        if (msg.id.fromMe || !isPerson(id) || !SPOKEN.has(msg.type)) return;
        const chat = store().Chat.get(msg.id.remote);
        // Why a message stays unannounced is told too, without a word of it: the app's status page shows it.
        const quiet = now() - (msg.t || 0) > (Date.now() - opened) / 1000 + FRESH_S ? "old"
            : Date.now() < settling ? "settling" // the app's next look at what is unread finds it, by the mutes that have come by then
            : chat && locked(chat) ? "locked" : chat && silenced(msg, chat) ? "muted" : "";
        // A muted group's message is still told, marked: the car shows it for a moment and says nothing.
        const silent = quiet === "muted" && /@g\.us$/.test(id) && muted(chat) && !chat.archive;
        if (quiet && !silent) return post({ event: "quiet", why: quiet });
        post({ event: "message", ...messageOf(msg), silent });
        // Never waited for: the message is what matters, and the picture may take long or never come.
        const picture = chat && await pictureOf(chat);
        if (picture) post({ event: "picture", chat: id, picture });
    }

    let hooked = false;

    function hook() {
        if (hooked) return true;
        const s = store();
        if (!s || !s.Msg || !s.Chat) return false;
        s.Msg.on("add", (msg) => {
            if (!msg.isNewMsg) return;
            // Still encrypted: it gets its real type once the keys arrive.
            if (msg.type === "ciphertext") msg.once("change:type", () => announce(msg));
            else announce(msg);
        });
        s.Chat.on("change:unreadCount", (chat) => {
            if (!chat.unreadCount) post({ event: "read", chat: idOf(chat.id) });
        });
        return (hooked = true);
    }

    let lastState = "";
    let signingIn = false;

    /** login: waiting to be linked; ready: signed in and listening; loading: neither yet. */
    function state() {
        if (document.getElementById("side")) return hook() ? "ready" : "limited";
        return document.querySelector("canvas") ? "login" : "loading";
    }

    function tellState(force) {
        const is = state();
        if (!force && is === lastState) return;
        if (is === "login") signingIn = true;
        if (is === "ready" && signingIn) { signingIn = false; settling = Date.now() + SETTLE_MS; }
        lastState = is;
        post({ event: "state", state: is, missing: [...missing] });
        if (is === "ready") tellMe();
    }

    /** This person's own profile picture, for the app's button. */
    async function tellMe() {
        const me = mod("WAWebUserPrefsMeUser");
        const id = me && (me.getMaybeMePnUser() || me.getMaybeMeLidUser());
        const picture = id ? await pictureOf({ id }) : null;
        if (picture) post({ event: "me", picture });
    }

    // --- layout ---------------------------------------------------------------------------------------------------

    let openChat; // the conversation element on screen, to tell a new one from the same one
    let lastView = "";

    function setView(view) {
        root.setAttribute("data-car-view", view);
        const chat = view === "chat" ? activeChat() : null;
        const now = { event: "view", view: view, panel: !!panelBack(), chat: chat ? idOf(chat.id) : "", name: chat ? chatName(chat) : "" };
        if (JSON.stringify(now) === lastView) return;
        lastView = JSON.stringify(now);
        post(now);
    }

    /** The back (or close) button of the side panel on screen (settings, new chat, contact details); null with none. */
    const panelBack = () => document.querySelector(["left", "middle", "right"].map((d) => `[data-testid="drawer-${d}"] header button`).join());

    function activeChat() {
        const s = store();
        if (!s) return null;
        return (s.Chat.getActive && s.Chat.getActive()) || s.Chat.getModelsArray().find((c) => c.active) || null;
    }

    function layout() {
        if (root.getAttribute("data-car") !== "off") root.setAttribute("data-car", window.innerWidth < NARROW_PX ? "narrow" : "wide");
        const main = document.getElementById("main");
        if (main !== openChat) {
            openChat = main;
            setView(main ? "chat" : "list");
        } else setView(root.getAttribute("data-car-view")); // another conversation may be open in the same element
        tellState(false);
    }

    let pending = false;
    const later = () => {
        if (pending) return;
        pending = true;
        setTimeout(() => { pending = false; layout(); }, 120);
    };
    new MutationObserver(later).observe(root, { childList: true, subtree: true });
    window.addEventListener("resize", later);
    // A tap on the conversation that is still open behind the list brings it back.
    document.addEventListener("click", (e) => {
        if (e.target.closest && e.target.closest("#pane-side [role=listitem], #pane-side [role=row]") && document.getElementById("main")) setTimeout(() => setView("chat"), 80);
    }, true);
    // The engine under this page plays everything on the car's media channel, and without asking for the sound's turn
    // (audio focus), which leaves it barely audible; asking would stop the music, and lowering the music lowers that
    // whole channel, this page's sound with it. So a voice message is handed to the app, which plays it where the
    // navigation's voice plays, the music lowered under it: the page's own element plays on, silenced, and keeps the
    // bar, the speed button and the seeking. WhatsApp plays from elements that are not in the page, so no event of
    // theirs reaches the document: play() itself tells. If the sound can't be handed over, the element plays as before.
    if (typeof HTMLAudioElement !== "undefined") {
        let current = null, sent = "";
        // start: it begins now, so the app chimes first; not so when it goes on after a pause, a seek or a change of speed.
        const tell = (el, start) => post({ event: "voice", what: "play", src: el.currentSrc || el.src, at: el.currentTime, rate: el.playbackRate, start });
        // These events come late: the pause or emptied of WhatsApp readying the element arrives after its play(), so what
        // counts is whether the element plays now. At its end the app, a moment behind, is left to finish by itself.
        const stopped = (e) => {
            const el = e.target;
            if (current !== el || !(el.paused || el.ended || el.error)) return;
            current = null;
            if (!el.ended) post({ event: "voice", what: "stop" });
        };
        const moved = (e) => { if (current === e.target && !e.target.paused) tell(e.target, false); };
        const take = async (el) => {
            const src = el.currentSrc || el.src;
            if (!src) return;
            if (!el.carHeard) {
                el.carHeard = true;
                for (const end of ["pause", "ended", "error", "emptied"]) el.addEventListener(end, stopped);
                for (const change of ["seeked", "ratechange"]) el.addEventListener(change, moved);
            }
            try {
                el.muted = true;
                current = el;
                await null; // play() itself runs first
                if (sent !== src) {
                    const data = new Uint8Array(await (await fetch(src)).arrayBuffer());
                    let bytes = "";
                    for (let i = 0; i < data.length; i += 0x8000) bytes += String.fromCharCode.apply(null, data.subarray(i, i + 0x8000));
                    post({ event: "voice", what: "load", src, audio: btoa(bytes) });
                    sent = src;
                }
                if (current === el && !el.paused) tell(el, el.currentTime < 1);
            } catch (e) {
                if (current === el) current = null;
                el.muted = false;
            }
        };
        const play = HTMLMediaElement.prototype.play;
        HTMLMediaElement.prototype.play = function () {
            // Not a call's own tones: the app would turn the music's channel down under them, and the call is heard on it.
            if (this instanceof HTMLAudioElement && !inCall) take(this);
            return play.apply(this, arguments);
        };
    }
    // WhatsApp puts the cursor in a text box by itself, with every chat and panel it opens, and the keyboard would then
    // cover half of it: the app shows the keyboard only after a touch on a box, or on the row it is in. The cursor itself
    // is left alone: taken away, WhatsApp puts it back at once, for ever.
    document.addEventListener("pointerdown", (e) => {
        const at = e.target;
        if (!at.closest) return;
        const box = at.closest('[contenteditable="true"], input, textarea, [data-testid="compose-box"]') || (at.parentElement && at.parentElement.querySelector(':scope > input, :scope > [contenteditable="true"]'));
        if (box) post({ event: "box" });
    }, true);

    // As wide as the screen, and as tall as what the keyboard leaves of it: by default the page keeps its full height
    // and the keyboard covers the box being typed in.
    document.addEventListener("DOMContentLoaded", () => {
        let meta = document.querySelector("meta[name=viewport]");
        if (!meta) {
            meta = document.createElement("meta");
            meta.name = "viewport";
            document.head.appendChild(meta);
        }
        meta.content = "width=device-width, initial-scale=1, interactive-widget=resizes-content";
    });
    // The page's own modules finish loading without changing the page.
    setInterval(() => tellState(false), 2000);
    setInterval(() => { if (lastState === "ready") tellCall(); }, 1000);

    // --- what the app may ask -------------------------------------------------------------------------------------

    const plain = (s) => (s || "").normalize("NFD").replace(/[̀-ͯ]/g, "").toLowerCase().replace(/[^\p{L}\p{N}]+/gu, " ").trim();

    const LINKING = new Set(["de", "da", "do", "das", "dos", "del", "di", "e", "y"]); // said or left out of a name at will
    const wordsOf = (s) => plain(s).split(" ").filter((w) => w && !LINKING.has(w));

    /** How well [name] answers to [wanted]: 3 the same, 2 a whole word or the start, 1 somewhere in it or all its words in any order, 0 not at all. */
    function match(name, wanted) {
        const n = plain(name);
        if (!n || !wanted) return 0;
        if (n === wanted) return 3;
        if (` ${n} `.includes(` ${wanted} `) || n.startsWith(wanted)) return 2;
        const words = wordsOf(wanted), has = wordsOf(name);
        return n.includes(wanted) || (words.length && words.every((w) => has.includes(w))) ? 1 : 0;
    }

    /**
     * For when nobody answers to [to]: who shares a word with it, by the name saved or, in a chat, the one they gave
     * themselves. Only ever to ask which one is meant: a name of one's own making can be anybody's.
     */
    function near(to) {
        const words = wordsOf(to).filter((w) => w.length > 2);
        const s = store();
        const all = s.Chat.getModelsArray().filter((c) => !locked(c)).flatMap((c) => [chatName(c), c.contact && c.contact.pushname].map((name) => ({ id: idOf(c.id), name, recent: c.t || 0 })))
            .concat(s.Contact.getModelsArray().filter((c) => c.name && !c.isMe).map((c) => ({ id: idOf(c.id), name: contactName(c), recent: 0 })))
            .filter((f) => f.name && isPerson(f.id));
        for (const f of all) { const has = wordsOf(f.name); f.shared = words.filter((w) => has.includes(w)).length; }
        const seen = new Set();
        return all.filter((f) => f.shared).sort((a, b) => b.shared - a.shared || b.recent - a.recent)
            .filter((f) => !seen.has(plain(f.name)) && seen.add(plain(f.name))).slice(0, 6).map((f) => ({ id: f.id, name: f.name }));
    }

    /** The chats and contacts [to] can mean, best first; only the best rank, so "Ana" never also offers "Mariana". */
    function candidates(to) {
        const wanted = plain(to);
        const found = new Map();
        const s = store();
        const add = (id, name, rank, recent) => {
            if (!rank || !isPerson(id)) return;
            const old = found.get(id);
            if (!old || old.rank < rank) found.set(id, { id, name, rank, recent });
        };
        s.Chat.getModelsArray().filter((c) => !locked(c)).forEach((c) => add(idOf(c.id), chatName(c), match(chatName(c), wanted), c.t || 0));
        // Only people in the address book: every stranger of every group is a contact too.
        s.Contact.getModelsArray().filter((c) => c.name && !c.isMe).forEach((c) => add(idOf(c.id), contactName(c), match(contactName(c), wanted), 0));
        const best = Math.max(0, ...[...found.values()].map((f) => f.rank));
        const seen = new Set();
        return [...found.values()].filter((f) => f.rank === best).sort((a, b) => b.recent - a.recent)
            // The same person can be there twice, by number and by hidden id.
            .filter((f) => !seen.has(plain(f.name)) && seen.add(plain(f.name))).slice(0, 6).map((f) => ({ id: f.id, name: f.name }));
    }

    async function chatOf(id) {
        const wid = mod("WAWebWidFactory").createWid(id);
        const chat = store().Chat.get(wid);
        if (chat) return chat;
        const made = await mod("WAWebFindChatAction").findOrCreateLatestChat(wid);
        return made && made.chat && (store().Chat.get(made.chat.id) || made.chat);
    }

    const editable = (where) => document.querySelector(`${where} [contenteditable="true"], ${where} input[type="text"]`);

    /** Empties a text box the way a keyboard does. WhatsApp's editor keeps its own copy of the text and ignores execCommand's delete. */
    async function clear(box) {
        box.focus();
        if (box.select) { box.select(); document.execCommand("delete"); return; }
        if (!box.innerText.trim()) return;
        window.getSelection().selectAllChildren(box);
        await sleep(100); // the editor follows the selection a moment later
        box.dispatchEvent(new InputEvent("beforeinput", { inputType: "deleteContentBackward", bubbles: true, cancelable: true }));
        await sleep(100);
    }

    async function type(where, text, replace) {
        const box = editable(where);
        if (!box) return false;
        if (replace) await clear(box);
        box.focus();
        return document.execCommand("insertText", false, text);
    }

    const sendText = (chat, text) => mod("WAWebSendTextMsgChatAction").sendTextMsgToChat(chat, text, {});

    async function openConversation(id) {
        const chat = await chatOf(id);
        if (!chat) throw new Error("no_chat");
        await mod("WAWebCmd").Cmd.openChatBottom({ chat });
        for (let i = 0; i < 20 && !editable("#main footer"); i++) await sleep(150);
        setView("chat");
        return chat;
    }

    /** The last [limit] messages of [c] that are [wanted], oldest first; fetched when the page holds fewer. */
    async function lastOf(c, limit, wanted) {
        const held = () => c.msgs.getModelsArray().filter(wanted);
        const earlier = mod("WAWebChatLoadMessages");
        for (let i = 0; earlier && i < 3 && held().length < limit; i++) {
            const got = await within(earlier.loadEarlierMsgs({ chat: c }), 4000);
            if (!got || !got.length) break;
        }
        return held().sort((a, b) => a.t - b.t).slice(-limit);
    }

    // --- calls ----------------------------------------------------------------------------------------------------

    // WhatsApp's numbers for where a call is (WAWebVoipWaCallEnums.CallState); the others are on their way to being answered.
    const CALL_OVER = new Set([0, 7, 13]), CALL_COMING = new Set([3, 8]), CALL_TALKING = new Set([6, 11]);
    const ENDED_BY_ME = 2; // WAWebVoipSignalingEnums.EndCallReason.Self
    const START_MS = 20 * 1000; // less than the app waits for an answer
    let inCall = false;
    let called = ""; // who the app last asked to call: a call under way names its person only once it is set up
    let lastCall = "";

    /** Tells the app of the call under way, whoever started it and wherever it is ended: "" none, incoming, calling, talking. */
    function tellCall() {
        const calls = mod("WAWebCallCollection");
        const call = calls && calls.activeCall;
        const at = call ? call.getState() : 0;
        const state = !call || CALL_OVER.has(at) ? (calls && calls.pendingOutgoingCall ? "calling" : "")
            : CALL_COMING.has(at) || (at == null && !call.outgoing) ? "incoming" : CALL_TALKING.has(at) ? "talking" : "calling";
        inCall = state === "calling" || state === "talking";
        const chat = call && call.peerJid && store().Chat.get(call.groupJid || call.peerJid);
        const now = { event: "call", state, name: !state ? "" : chat ? chatName(chat) : called };
        if (JSON.stringify(now) === lastCall || (!state && !lastCall)) return;
        lastCall = state ? JSON.stringify(now) : "";
        post(now);
    }

    /** Whether WhatsApp Web itself would offer to call [chat]. */
    function canCall(chat) {
        try { return mod("WAWebShouldShowCallButtons").getCallButtonsState(chat).shouldShow; } catch (e) { return true; } // gone, or changed under us: the call itself will tell
    }

    // --- what the page keeps on the car ---------------------------------------------------------------------------

    // WhatsApp Web keeps months of messages, and an index of every word in them: over a gigabyte on a small disk. Old
    // ones are taken straight out of its database here on the car. Never by WhatsApp's own ways of deleting, which
    // would tell the phone to. Its keys and the sign-in are in other databases, and are not touched.
    const KEEP_MESSAGES = 50; // of a chat used in the last KEEP_DAYS
    const KEEP_LAST = 5; // of any other: the chat list shows the last one that has something to show
    const KEEP_DAYS = 30;
    const KEEP_MEDIA = 30e6; // bytes of pictures and sounds, before they are all dropped
    const BATCH = 500; // rows at a time, each its own transaction: WhatsApp's own work goes on in between, and a car switched off halfway loses nothing
    /** What belongs to a message, by the field that names it. */
    const BELONGS = { "message-info": "msgKey", "reporting-info": "msgKey", "message-association": "msgKey", reactions: "parentMsgKey", "poll-votes": "parentMsgKey" };

    const result = (request) => new Promise((done, failed) => { request.onsuccess = () => done(request.result); request.onerror = () => failed(request.error); });
    const finished = (work) => new Promise((done, failed) => { work.oncomplete = () => done(); work.onerror = work.onabort = () => failed(work.error || new Error("aborted")); });

    /** Runs [work] on WhatsApp's database [name]; nothing when there is none, as opening it would make one. */
    async function withDatabase(name, work) {
        if (!(await indexedDB.databases()).some((d) => d.name === name)) return;
        const db = await result(indexedDB.open(name));
        db.onversionchange = () => db.close(); // WhatsApp wants to change it: never in its way
        try { await work(db); } finally { db.close(); }
    }

    async function eachRow(db, name, see) {
        for (let last; ;) {
            const rows = db.transaction(name).objectStore(name);
            const range = last === undefined ? null : IDBKeyRange.lowerBound(last, true);
            const [keys, values] = await Promise.all([result(rows.getAllKeys(range, BATCH)), result(rows.getAll(range, BATCH))]);
            if (!keys.length) return;
            keys.forEach((key, i) => see(key, values[i]));
            last = keys[keys.length - 1];
        }
    }

    async function drop(db, name, keys) {
        for (let i = 0; i < keys.length; i += BATCH) {
            const work = db.transaction(name, "readwrite");
            const rows = work.objectStore(name);
            keys.slice(i, i + BATCH).forEach((key) => rows.delete(key));
            await finished(work);
        }
    }

    /** Which of [rows] ({id, chat, t, keep}) are to go: all but the newest of each chat, its unread ones, and those to keep. */
    function surplus(rows, unread, at) {
        const chats = new Map();
        for (const row of rows) { if (!chats.has(row.chat)) chats.set(row.chat, []); chats.get(row.chat).push(row); }
        const gone = new Set();
        for (const [chat, list] of chats) {
            list.sort((a, b) => b.t - a.t);
            const enough = Math.max(list[0].t > at - KEEP_DAYS * 86400 ? KEEP_MESSAGES : KEEP_LAST, (unread.get(chat) || 0) + KEEP_LAST);
            // Nothing of the last hour: WhatsApp may still be at work on it.
            for (const row of list.slice(enough)) if (!row.keep && row.t < at - 3600) gone.add(row.id);
        }
        return gone;
    }

    async function trimMessages(told) {
        await withDatabase("model-storage", async (db) => {
            const has = (name) => db.objectStoreNames.contains(name);
            if (!has("message") || !has("chat")) throw new Error("no_messages");
            const unread = new Map(), pinned = new Set(), rows = [];
            await eachRow(db, "chat", (key, chat) => unread.set(String(key), chat.unreadCount));
            if (has("pinned-messages")) await eachRow(db, "pinned-messages", (key, pin) => pinned.add(pin.parentMsgKey));
            const s = store();
            const current = activeChat();
            const open = current ? idOf(current.id) : "";
            await eachRow(db, "message", (key, msg) => {
                const chat = String(key).split("_")[1]; // true_<chat>_<message>, whoever wrote it
                // Of the open conversation, and what WhatsApp has at hand, nothing goes from under it. Not of a kind known here: left alone.
                const keep = !chat || !(msg.t > 0) || chat === open || !!msg.isStarred || pinned.has(key) || !!s.Msg.get(key);
                rows.push({ id: key, chat: chat || "", t: msg.t || 0, keep });
            });
            const gone = surplus(rows, unread, now());
            // First what belongs to them: were it left for last, a car switched off in between would leave it for good.
            for (const [name, field] of Object.entries(BELONGS)) {
                if (!has(name)) continue;
                const theirs = [];
                await eachRow(db, name, (key, row) => { if (gone.has(row[field])) theirs.push(key); });
                await drop(db, name, theirs);
            }
            await drop(db, "message", [...gone]);
            told.gone = gone.size;
            told.kept = rows.length - gone.size;
        });
    }

    /** Empties the index of words. WhatsApp's own note that it is complete stays, so it is not built again; new messages are still added. */
    async function trimIndex(told) {
        await withDatabase("fts-storage", async (db) => {
            const name = "fts-v3-index";
            if (!db.objectStoreNames.contains(name)) return;
            for (; ;) {
                const keys = await result(db.transaction(name).objectStore(name).getAllKeys(null, BATCH));
                if (!keys.length) return;
                const work = db.transaction(name, "readwrite");
                work.objectStore(name).delete(IDBKeyRange.bound(keys[0], keys[keys.length - 1]));
                await finished(work);
                told.index += keys.length;
            }
        });
    }

    /** Pictures and sounds seen here: WhatsApp fetches them again when they are opened. */
    async function trimMedia(all) {
        await withDatabase("lru-media-storage-idb", async (db) => {
            const name = "lru-media-meta-info";
            if (!db.objectStoreNames.contains(name)) return;
            let size = 0;
            const keys = [];
            await eachRow(db, name, (key, row) => { size += row.size || 0; keys.push(key); });
            if (!all && size < KEEP_MEDIA) return;
            if (await caches.has("lru-media-array-buffer-cache")) {
                // One by one: the store itself may be in WhatsApp's hands.
                const saved = await caches.open("lru-media-array-buffer-cache");
                for (const key of await saved.keys()) await saved.delete(key);
            }
            await drop(db, name, keys);
        });
    }

    let trimming = false;

    async function trim(all) {
        const began = Date.now();
        const told = { event: "trimmed", gone: 0, kept: 0, index: 0 };
        // Each by itself: one that WhatsApp has changed does not hold up the others.
        for (const part of [() => trimIndex(told), () => trimMedia(all), () => trimMessages(told)]) {
            try { await part(); } catch (e) { told.error = String((e && e.message) || e); }
        }
        trimming = false;
        post({ ...told, ms: Date.now() - began });
    }

    const commands = {
        /** Drops old messages, the search index and saved media ([all] of it, or only when it is much). Takes minutes: it answers at once, and says "trimmed" at the end. */
        trim({ all }) {
            if (!trimming) { trimming = true; trim(!!all); }
            return {};
        },

        hello() { lastView = ""; tellState(true); layout(); return {}; },

        /** The car layout on or off; off leaves WhatsApp's own page as it is. */
        style({ on }) {
            if (on) root.removeAttribute("data-car"); else root.setAttribute("data-car", "off");
            layout();
            return {};
        },

        back() {
            const panel = panelBack();
            if (panel) { panel.click(); return {}; }
            // The list comes to the front whether or not WhatsApp closes the conversation.
            const cmd = mod("WAWebCmd");
            if (cmd && cmd.Cmd.closeActiveChat) cmd.Cmd.closeActiveChat();
            setView("list");
            return {};
        },

        find({ to }) {
            const digits = to.replace(/[\s()+.-]/g, "");
            if (/^\d{8,15}$/.test(digits)) {
                return mod("WAWebQueryExistsJob").queryWidExists(mod("WAWebWidFactory").createWid(digits + "@c.us"))
                    .then((r) => ({ found: r && r.wid ? [{ id: idOf(r.wid), name: to }] : [] }));
            }
            const found = candidates(to);
            if (found.length) return { found };
            const s = store(), people = s.Contact.getModelsArray();
            // How much there was to look through: few contacts mean that WhatsApp had not brought them all yet.
            return { found, near: near(to), looked: `chats ${s.Chat.getModelsArray().length}, contacts ${people.length}, saved ${people.filter((c) => c.name).length}` };
        },

        chats({ limit = 10, unread = false }) {
            const all = store().Chat.getModelsArray().filter((c) => isPerson(idOf(c.id)) && !c.archive && !locked(c) && (!unread || c.unreadCount));
            return { chats: all.sort((a, b) => (b.t || 0) - (a.t || 0)).slice(0, limit).map((c) => ({ id: idOf(c.id), name: chatName(c), unread: Math.max(0, c.unreadCount || 0), time: c.t || 0, muted: muted(c) })) };
        },

        async messages({ chat, limit = 10 }) {
            const c = await chatOf(chat);
            if (!c) throw new Error("no_chat");
            return { name: chatName(c), messages: (await lastOf(c, limit, (m) => SPOKEN.has(m.type))).map(messageOf) };
        },

        /**
         * What is unread, at most [maxAge] seconds old, and would have been announced: for whatever was missed, or
         * announced and lost since. [now] is WhatsApp's clock, for the app to tell how far the car's is off.
         */
        async unread({ maxAge, limit = 8 }) {
            if (Date.now() < settling) return { messages: [], now: now() };
            const since = now() - maxAge;
            const chats = store().Chat.getModelsArray().filter((c) => c.unreadCount > 0 && (c.t || 0) >= since && isPerson(idOf(c.id)) && !locked(c));
            // Side by side: one slow chat must not make the page look hung. Nor one that cannot be read hide the others.
            const each = await Promise.all(chats.map(async (c) => {
                try {
                    const theirs = await lastOf(c, Math.min(c.unreadCount, limit), (m) => !m.id.fromMe);
                    return theirs.filter((m) => SPOKEN.has(m.type) && (m.t || 0) >= since && !silenced(m, c)).map(messageOf);
                } catch (e) { return []; }
            }));
            return { messages: each.flat().sort((a, b) => a.time - b.time), now: now() };
        },

        /** A voice message's sound, as base64, for the car to play. */
        async voice({ chat, message }) {
            const c = await chatOf(chat);
            if (!c) throw new Error("no_chat");
            const msg = store().Msg.get(message) || (await lastOf(c, 20, (m) => idOf(m.id) === message))[0];
            if (!msg || !VOICE.has(msg.type) || idOf(msg.id.remote) !== idOf(c.id)) throw new Error("no_voice");
            const data = await soundOf(msg);
            // shortcut: the answer crosses a binder call (about 1 MB at most), so a voice message over a few minutes is refused; hand a file over if that matters.
            if (data.length > MAX_VOICE_BYTES) throw new Error("too_long");
            let s = "";
            for (let i = 0; i < data.length; i += 0x8000) s += String.fromCharCode.apply(null, data.subarray(i, i + 0x8000));
            return { audio: btoa(s), mime: msg.mimetype || "audio/ogg" };
        },

        async send({ chat, text }) {
            const c = await chatOf(chat);
            if (!c) throw new Error("no_chat");
            await sendText(c, text);
            return { name: chatName(c) };
        },

        /** Starts a voice call. It goes on in the page, seen or not; its course is told as "call" events. */
        async call({ chat }) {
            const c = await chatOf(chat);
            if (!c) throw new Error("no_chat");
            const calls = mod("WAWebCallCollection"), starter = mod("WAWebVoipStartCall"), rules = mod("WAWebVoipGatingUtils");
            if (!calls || !starter || (rules && !rules.isCallingEnabled())) throw new Error("no_calls");
            if (/@g\.us$/.test(idOf(c.id)) || !canCall(c)) throw new Error("cannot_call");
            if (calls.activeCall || calls.pendingOutgoingCall) throw new Error("in_call");
            called = chatName(c);
            inCall = true;
            try {
                // The app has the driver's yes already: "user_gesture" keeps WhatsApp from asking a second time, on a screen nobody sees.
                const started = await within(starter.startWAWebVoipCall(c.id, false, undefined, 0, null, { entryTrust: "user_gesture" }), START_MS);
                if (!started) {
                    const undo = mod("WAWebVoipCancelOutgoingCall");
                    if (undo) undo.cancelPendingOutgoingCall();
                    throw new Error("not_started");
                }
            } finally { tellCall(); }
            return { name: called };
        },

        /** Ends the call, or the attempt at one. */
        async hangup() {
            const calls = mod("WAWebCallCollection");
            if (calls && calls.pendingOutgoingCall) mod("WAWebVoipCancelOutgoingCall").cancelPendingOutgoingCall();
            if (calls && calls.activeCall) await (await mod("WAWebVoipStackInterface").getVoipStackInterface()).endCall(ENDED_BY_ME, true);
            tellCall();
            return {};
        },

        async read({ chat }) {
            const c = await chatOf(chat);
            await mod("WAWebUpdateUnreadChatAction").sendSeen({ chat: c, threadId: undefined, afterAvailable: false }); // or it waits until someone looks at the page
            return {};
        },

        /** Mutes the conversation for [hours] (WhatsApp's own shortest choice), on the person's other devices too. */
        async mute({ chat, hours = 8 }) {
            const c = await chatOf(chat);
            if (!c) throw new Error("no_chat");
            await c.mute.mute({ expiration: now() + hours * 3600, sendDevice: true });
            return { name: chatName(c) };
        },

        async open({ chat, text }) {
            const c = await openConversation(chat);
            if (text) await type("#main footer", text, true);
            return { name: chatName(c) };
        },

        /** Dictated words, into the open conversation's draft. */
        async insert({ text }) {
            if (!await type("#main footer", text, false)) throw new Error("no_text_box");
            return {};
        },

        /** Sends what is in the open conversation's box. Not by its button: that one has only a translated name, and others beside it. */
        async sendDraft() {
            const box = editable("#main footer");
            const chat = activeChat();
            const text = box ? box.innerText.trim() : "";
            if (!chat || !text) throw new Error("no_text");
            await sendText(chat, text);
            await clear(box);
            return {};
        },

        async clearDraft() {
            const box = editable("#main footer");
            if (box) await clear(box);
            return {};
        },
    };

    document.addEventListener("car-in", async (e) => {
        const msg = JSON.parse(e.detail);
        let reply;
        try {
            if (!Object.hasOwn(commands, msg.cmd)) throw new Error("unknown_command");
            reply = { ok: true, result: await commands[msg.cmd](msg) };
        } catch (err) {
            reply = { ok: false, error: String((err && err.message) || err), missing: [...missing] };
        }
        if (msg.id !== undefined) post({ event: "reply", id: msg.id, ...reply });
    });
})();

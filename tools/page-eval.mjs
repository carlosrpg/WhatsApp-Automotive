// Runs a JavaScript expression in the page a debug build has open, through Gecko's remote debugger, and prints the result:
//   adb forward tcp:6080 localabstract:com.carlosrpg.whatsappauto/firefox-debugger-socket
//   node tools/page-eval.mjs "document.title"          (or a file: node tools/page-eval.mjs @script.js)
import { connect } from "node:net";
import { readFileSync } from "node:fs";

const code = process.argv[2].startsWith("@") ? readFileSync(process.argv[2].slice(1), "utf8") : process.argv[2];
const socket = connect(6080, "127.0.0.1");
let buffer = Buffer.alloc(0);
const waiting = [];
const seen = [];
socket.on("data", (d) => {
    buffer = Buffer.concat([buffer, d]);
    for (;;) {
        const colon = buffer.indexOf(58);
        if (colon < 0) return;
        const length = +buffer.subarray(0, colon);
        if (buffer.length < colon + 1 + length) return;
        seen.push(JSON.parse(buffer.subarray(colon + 1, colon + 1 + length)));
        buffer = buffer.subarray(colon + 1 + length);
        waiting.slice().forEach((w) => w());
    }
});
const until = (test) => new Promise((done) => {
    const look = () => { const i = seen.findIndex(test); if (i < 0) return; const m = seen.splice(i, 1)[0]; waiting.splice(waiting.indexOf(look), 1); done(m); };
    waiting.push(look); look();
});
const ask = (to, type, more = {}) => { const s = Buffer.from(JSON.stringify({ to, type, ...more })); socket.write(`${s.length}:`); socket.write(s); return until((m) => m.from === to && !m.type); };
setTimeout(() => { console.error("timed out"); process.exit(1); }, 40000).unref();
await until((m) => m.from === "root");
const { tabs } = await ask("root", "listTabs");
const tab = tabs.find((t) => /^http/.test(t.url)) ?? tabs[0];
const { frame } = await ask(tab.actor, "getTarget");
const { resultID } = await ask(frame.consoleActor, "evaluateJSAsync", { text: `(async()=>JSON.stringify(await (${code})))()`, mapped: { await: true } });
const r = await until((m) => m.type === "evaluationResult" && m.resultID === resultID);
let out = r.topLevelAwaitRejected ? "the expression threw" : r.exceptionMessage ?? r.result;
if (out?.type === "longString") out = (await ask(out.actor, "substring", { start: 0, end: out.length })).substring;
console.log(typeof out === "string" ? out : JSON.stringify(out));
process.exit(0);

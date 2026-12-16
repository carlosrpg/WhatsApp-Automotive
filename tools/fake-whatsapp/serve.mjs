// Serves the stand-in page to a debug build (built with -PwaUrl=http://localhost:8099/) and drives it:
//   node tools/fake-whatsapp/serve.mjs            then: adb reverse tcp:8099 tcp:8099
//   curl -d "fake.receive('ana','oi')" localhost:8099/run      runs a line in the page, prints its result
import { createServer } from "node:http";
import { readFileSync } from "node:fs";

const page = new URL("./index.html", import.meta.url);
const queue = [];
let waiting = null; // the page's open request for its next command
const results = [];

const hand = () => {
    if (!waiting || !queue.length) return;
    waiting.writeHead(200, { "content-type": "application/json" }).end(JSON.stringify({ run: queue.shift() }));
    waiting = null;
};
const body = (req) => new Promise((done) => { let s = ""; req.on("data", (d) => (s += d)).on("end", () => done(s)); });

createServer(async (req, res) => {
    const path = req.url.split("?")[0];
    if (path === "/next") {
        waiting?.writeHead(204).end();
        waiting = res;
        req.on("close", () => { if (waiting === res) waiting = null; });
        hand();
    } else if (path === "/result") {
        results.shift()?.writeHead(200).end(await body(req) + "\n");
        res.writeHead(204).end();
    } else if (path === "/run") {
        queue.push(await body(req));
        results.push(res);
        hand();
    } else if (path === "/") res.writeHead(200, { "content-type": "text/html", "cache-control": "no-store" }).end(readFileSync(page));
    else res.writeHead(404).end();
}).listen(8099, "127.0.0.1", () => console.log("http://localhost:8099/"));

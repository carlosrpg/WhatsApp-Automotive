// Carries JSON strings between the app (native port) and car.js, which runs among the page's own scripts.
let port = null;

function connect() {
    port = browser.runtime.connectNative("car");
    port.onMessage.addListener((msg) => document.dispatchEvent(new CustomEvent("car-in", { detail: JSON.stringify(msg) })));
    port.onDisconnect.addListener(() => { port = null; setTimeout(connect, 1000); });
    // A new port: the app asks for the current state again.
    document.dispatchEvent(new CustomEvent("car-in", { detail: '{"cmd":"hello"}' }));
}

document.addEventListener("car-out", (e) => { if (port) port.postMessage(JSON.parse(e.detail)); });
connect();

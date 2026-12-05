importScripts('config.js');

let socket = null;
let reconnectTimer = null;
let latestStressScore = 0;
const BACKEND_WS_URL = FRIDAY_CONFIG.wsUrl;

function broadcastToAllTabs(payload) {
    chrome.tabs.query({}, (tabs) => {
        tabs.forEach((tab) => {
            if (tab.id) {
                chrome.tabs.sendMessage(tab.id, payload).catch(() => {});
            }
        });
    });
}

function broadcastConnectionState(isConnected) {
    broadcastToAllTabs({ type: "CONNECTION_STATUS", status: isConnected });
}

function connectWebSocket() {
    if (socket && (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING)) {
        return;
    }

    try {
        socket = new WebSocket(BACKEND_WS_URL);
    } catch (err) {
        console.warn("[FRIDAY Background] WebSocket init error:", err);
        scheduleReconnect();
        return;
    }

    socket.onopen = () => {
        console.log("[FRIDAY Background] WebSocket Connected to Hub Server.");
        broadcastConnectionState(true);

        chrome.storage.local.get(["session_id"], (result) => {
            if (!socket || socket.readyState !== WebSocket.OPEN) return;
            const regMsg = {
                type: "REGISTER",
                session_id: result.session_id || null
            };
            socket.send(JSON.stringify(regMsg));
        });
    };

    socket.onmessage = (event) => {
        try {
            const payload = JSON.parse(event.data);
            if (!payload || typeof payload !== "object") return;

            if (payload.type === "REGISTERED" && payload.session_id) {
                chrome.storage.local.set({ session_id: payload.session_id });
            }

            if (payload.type === "INTERRUPTION_SHIELD") {
                latestStressScore = Number(payload.stress_score) || 0;
                broadcastToAllTabs(payload);
            } else if (payload.type === "PENDING_HANDOFF") {
                broadcastToAllTabs(payload);
            } else {
                chrome.tabs.query({ active: true, currentWindow: true }, (tabs) => {
                    if (tabs[0] && tabs[0].id) {
                        chrome.tabs.sendMessage(tabs[0].id, payload).catch(() => {});
                    }
                });
            }
        } catch (err) {
            console.error("[FRIDAY Background] Error parsing frame message:", err);
        }
    };

    socket.onclose = () => {
        socket = null;
        broadcastConnectionState(false);
        scheduleReconnect();
    };

    socket.onerror = () => {
        broadcastConnectionState(false);
    };
}

function scheduleReconnect() {
    if (reconnectTimer) clearTimeout(reconnectTimer);
    reconnectTimer = setTimeout(() => {
        reconnectTimer = null;
        connectWebSocket();
    }, 5000);
}

function ensureKeepaliveAlarm() {
    if (chrome.alarms) {
        chrome.alarms.create("friday_keepalive", { periodInMinutes: 0.5 });
    }
}

if (chrome.alarms) {
    chrome.alarms.onAlarm.addListener((alarm) => {
        if (alarm.name !== "friday_keepalive") return;
        if (socket && socket.readyState === WebSocket.OPEN) {
            try {
                socket.send(JSON.stringify({ type: "PING" }));
            } catch (_e) {
                connectWebSocket();
            }
        } else {
            connectWebSocket();
        }
    });
}

if (chrome.tabs && chrome.tabs.onActivated) {
    chrome.tabs.onActivated.addListener((activeInfo) => {
        if (activeInfo && activeInfo.tabId) {
            chrome.tabs.sendMessage(activeInfo.tabId, {
                type: "INTERRUPTION_SHIELD",
                stress_score: latestStressScore
            }).catch(() => {});
        }
    });
}

// MV3 service worker wakes up on events; connect immediately on script load too.
ensureKeepaliveAlarm();
connectWebSocket();
chrome.runtime.onInstalled.addListener(() => {
    ensureKeepaliveAlarm();
    connectWebSocket();
});
chrome.runtime.onStartup.addListener(() => {
    ensureKeepaliveAlarm();
    connectWebSocket();
});

chrome.action.onClicked.addListener((tab) => {
    connectWebSocket();
    if (tab && tab.id) {
        chrome.tabs.sendMessage(tab.id, { type: "TOGGLE_SIDEBAR" }).catch(() => {});
    }
});

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
    if (sender && sender.id && sender.id !== chrome.runtime.id) {
        return false;
    }
    if (!message || typeof message !== "object") {
        return false;
    }

    if (message.action === "get_connection_status") {
        connectWebSocket();
        const isConnected = Boolean(socket && socket.readyState === WebSocket.OPEN);
        sendResponse({ status: isConnected });
        return true;
    }

    if (message.action === "send_to_backend") {
        connectWebSocket();
        const eventName = message.data && message.data.event;
        if (
            eventName === "HANDOFF_ALL_RESTORED" ||
            eventName === "HANDOFF_DISMISSED" ||
            eventName === "HANDOFF_IGNORED"
        ) {
            broadcastToAllTabs({ type: "DISMISS_HANDOFF_OVERLAY" });
        }
        if (socket && socket.readyState === WebSocket.OPEN) {
            socket.send(JSON.stringify(message.data));
            sendResponse({ sent: true });
        } else {
            sendResponse({ sent: false });
        }
        return true;
    }

    if (message.action === "fetch_telemetry_data") {
        connectWebSocket();
        chrome.storage.local.get(["session_id"], (result) => {
            const sessionId = result.session_id || "";
            const url = sessionId
                ? `${FRIDAY_CONFIG.telemetryUrl}?session_id=${encodeURIComponent(sessionId)}`
                : FRIDAY_CONFIG.telemetryUrl;

            fetch(url)
                .then((res) => {
                    if (!res.ok) throw new Error("HTTP error " + res.status);
                    return res.json();
                })
                .then((data) => sendResponse({ success: true, data }))
                .catch((err) => sendResponse({ success: false, error: err.message }));
        });
        return true;
    }

    return false;
});

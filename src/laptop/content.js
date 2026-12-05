// Must equal bands.focus_shield in src/shared/friday_model_spec.json (test_ml.py checks it).
const FRIDAY_FOCUS_SHIELD_THRESHOLD = 65;

let shadowRoot = null;
let containerDiv = null;
let sidebarElement = null;
let handleElement = null;
let shieldBanner = null;

const FRIDAY_STATE = {
    isConnected: false,
    activeTab: 'sense',
    isOpen: false
};

let backendData = null;
let fetchError = null;
let refreshInterval = null;
let youtubeTrackInterval = null;
let pageTrackInterval = null;

function escapeHtml(value) {
    if (value === null || value === undefined) return '';
    return String(value)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;')
        .replace(/'/g, '&#39;');
}

function sanitizeHttpUrl(rawUrl) {
    if (!rawUrl || typeof rawUrl !== 'string') return null;
    try {
        const parsed = new URL(rawUrl.trim());
        if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
            return parsed.href;
        }
    } catch (_err) {
        return null;
    }
    return null;
}

function sanitizeHexColor(rawColor, fallback = '#000000') {
    if (typeof rawColor === 'string' && /^#[0-9a-fA-F]{3,8}$/.test(rawColor.trim())) {
        return rawColor.trim();
    }
    return fallback;
}

function safeOpenUrl(rawUrl) {
    const safeUrl = sanitizeHttpUrl(rawUrl);
    if (safeUrl) {
        window.open(safeUrl, '_blank', 'noopener,noreferrer');
    }
    return safeUrl;
}

function stopTrackingIntervals() {
    if (refreshInterval) {
        clearInterval(refreshInterval);
        refreshInterval = null;
    }
    if (youtubeTrackInterval) {
        clearInterval(youtubeTrackInterval);
        youtubeTrackInterval = null;
    }
    if (pageTrackInterval) {
        clearInterval(pageTrackInterval);
        pageTrackInterval = null;
    }
}

function getIconSvg(name, size = 20) {
    const paths = {
        close: '<path d="M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z"/>',
        refresh: '<path d="M17.65 6.35C16.2 4.9 14.21 4 12 4c-4.42 0-7.99 3.58-7.99 8s3.57 8 7.99 8c3.73 0 6.84-2.55 7.73-6h-2.08c-.82 2.33-3.04 4-5.65 4-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z"/>',
        sensors: '<path d="M12 2C6.48 2 2 6.48 2 12c0 2.76 1.12 5.26 2.93 7.07l1.41-1.41C4.95 16.27 4 14.24 4 12c0-4.42 3.58-8 8-8s8 3.58 8 8c0 2.24-.95 4.27-2.34 5.66l1.41 1.41C20.88 17.26 22 14.76 22 12c0-5.52-4.48-10-10-10zm0 4c-3.31 0-6 2.69-6 6 0 1.66.67 3.16 1.76 4.24l1.42-1.42C8.4 14.05 8 13.08 8 12c0-2.21 1.79-4 4-4s4 1.79 4 4c0 1.08-.4 2.05-1.18 2.82l1.42 1.42C17.33 15.16 18 13.66 18 12c0-3.31-2.69-6-6-6zm0 4c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z"/>',
        sync: '<path d="M12 4V1L8 5l4 4V6c3.31 0 6 2.69 6 6 0 1.01-.25 1.97-.68 2.8l1.46 1.46C19.54 15.03 20 13.57 20 12c0-4.42-3.58-8-8-8zm0 14c-3.31 0-6-2.69-6-6 0-1.01.25-1.97.68-2.8L5.22 7.74C4.46 8.97 4 10.43 4 12c0 4.42 3.58 8 8 8v3l4-4-4-4v3z"/>',
        drafts: '<path d="M21.99 8c0-.72-.37-1.35-.94-1.7L12 1 2.95 6.3c-.57.35-.95.98-.95 1.7v10c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8zm-2 0l-8 5-8-5 8-5 8 5z"/>',
        description: '<path d="M14 2H6c-1.1 0-1.99.9-1.99 2L4 20c0 1.1.89 2 1.99 2H18c1.1 0 2-.9 2-2V8l-6-6zm2 16H8v-2h8v2zm0-4H8v-2h8v2zm-3-5V3.5L18.5 9H13z"/>',
        play_circle: '<path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 14.5v-9l6 4.5-6 4.5z"/>',
        category: '<path d="M12 2l-5.5 9h11L12 2zm0 3.84L13.93 9h-3.87L12 5.84zM17.5 13c-2.49 0-4.5 2.01-4.5 4.5s2.01 4.5 4.5 4.5 4.5-2.01 4.5-4.5-2.01-4.5-4.5-4.5zm0 7c-1.38 0-2.5-1.12-2.5-2.5s1.12-2.5 2.5-2.5 2.5 1.12 2.5 2.5-1.12 2.5-2.5 2.5zM3 13.5h8v8H3v-8zm2 2v4h4v-4H5z"/>',
        terminal: '<path d="M20 4H4c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2zm0 14H4V8h16v10zm-2-1H6v-2h12v2zm-4-4H6v-2h8v2z"/>',
        language: '<path d="M11.99 2C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2zm6.93 6h-2.95c-.32-1.25-.78-2.45-1.38-3.56 1.84.6 3.25 1.91 4.33 3.56zM12 4.04c.83 1.2 1.48 2.53 1.91 3.96h-3.82c.43-1.43 1.08-2.76 1.91-3.96zM4.26 14c-.16-.64-.26-1.31-.26-2s.1-1.36.26-2h3.38c-.08.66-.14 1.32-.14 2 0 .68.06 1.34.14 2H4.26zm.82 2h2.95c.32 1.25.78 2.45 1.38 3.56-1.84-.6-3.25-1.91-4.33-3.56zm2.95-8H5.08c1.09-1.65 2.5-2.96 4.33-3.56-.6 1.11-1.06 2.31-1.38 3.56zM12 19.96c-.83-1.2-1.48-2.53-1.91-3.96h3.82c-.43 1.43-1.08 2.76-1.91 3.96zM14.34 14H9.66c-.09-.66-.16-1.32-.16-2 0-.68.07-1.35.16-2h4.68c.09.65.16 1.32.16 2 0 .68-.07 1.34-.16 2zm.25 5.56c.6-1.11 1.06-2.31 1.38-3.56h2.95c-1.08 1.65-2.49 2.96-4.33 3.56zM16.36 14c.08-.66.14-1.32.14-2 0-.68-.06-1.34-.14-2h3.38c.16.64.26 1.31.26 2s-.1 1.36-.26 2h-3.38z"/>',
        open_in_new: '<path d="M19 19H5V5h7V3H5c-1.11 0-2 .9-2 2v14c0 1.1.89 2 2 2h14c1.1 0 2-.9 2-2v-7h-2v7zM14 3v2h3.59l-9.83 9.83 1.41 1.41L19 6.41V10h2V3h-7z"/>',
        lock: '<path d="M18 8h-1V6c0-2.76-2.24-5-5-5S7 3.24 7 6v2H6c-1.1 0-2 .9-2 2v10c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V10c0-1.1-.9-2-2-2zm-6 9c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2zm3.1-9H8.9V6c0-1.71 1.39-3.1 3.1-3.1 1.71 0 3.1 1.39 3.1 3.1v2z"/>',
        arrow_forward: '<path d="M12 4l-1.41 1.41L16.17 11H4v2h12.17l-5.58 5.59L12 20l8-8z"/>',
        pending: '<path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 14h-2v-2h2v2zm0-4h-2V7h2v5z"/>',
        check_circle: '<path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 15l-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z"/>',
        hub: '<path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-1 17h-2v-2h2v2zm2.07-7.75l-.9.92C13.45 12.9 13 13.5 13 15h-2v-.5c0-1.1.45-2.1 1.17-2.83l1.24-1.26c.37-.36.59-.86.59-1.41 0-1.1-.9-2-2-2s-2 .9-2 2H7c0-2.76 2.24-5 5-5s5 2.24 5 5c0 1.04-.42 1.99-1.07 2.75z"/>',
        alt_route: '<path d="M20 16h-5.5l-3.38-4.5 3.38-4.5H20v9zM8.5 7h5.5l3.38 4.5-3.38 4.5H8.5v-9zM3 9h4v6H3V9zm2 2v2h2v-2H5z"/>',
        psychology: '<path d="M12 2C6.48 2 2 6.48 2 12c0 2.21.72 4.25 1.93 5.92l.07.09L5 22h3.5v-2H10v-2h4v2h1.5v2H19l1-3.99.07-.09C21.28 16.25 22 14.21 22 12c0-5.52-4.48-10-10-10zm0 15c-2.76 0-5-2.24-5-5s2.24-5 5-5 5 2.24 5 5-2.24 5-5 5z"/>',
        shield: '<path d="M12 1L3 5v6c0 5.55 3.84 10.74 9 12 5.16-1.26 9-6.45 9-12V5l-9-4z"/>',
        notifications: '<path d="M12 22c1.1 0 2-.9 2-2h-4c0 1.1.89 2 2 2zm6-6v-5c0-3.07-1.64-5.64-4.5-6.32V4c0-.83-.67-1.5-1.5-1.5s-1.5.67-1.5 1.5v.68C7.63 5.36 6 7.92 6 11v5l-2 2v1h16v-1l-2-2z"/>',
        messages: '<path d="M20 2H4c-1.1 0-2 .9-2 2v18l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2z"/>',
        settings: '<path d="M19.14 12.94c.04-.31.06-.63.06-.94 0-.31-.02-.63-.06-.94l2.03-1.58c.18-.14.23-.41.12-.61l-1.92-3.32c-.12-.22-.37-.29-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54c-.04-.24-.24-.41-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58c-.18.14-.23.41-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z"/>',
        content_paste: '<path d="M19 2h-4.18C14.4.84 13.3 0 12 0c-1.3 0-2.4.84-2.82 2H5c-1.1 0-2 .9-2 2v16c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm-7 0c.55 0 1 .45 1 1s-.45 1-1 1-1-.45-1-1 .45-1 1-1zm5 16H7v-2h10v2zm0-4H7v-2h10v2zm0-4H7V8h10v2z"/>'
    };
    const path = paths[name] || paths.category;
    return `<svg class="friday-svg-icon" width="${Number(size) || 20}" height="${Number(size) || 20}" viewBox="0 0 24 24" fill="currentColor" style="display: inline-block; vertical-align: middle; flex-shrink: 0;">${path}</svg>`;
}

function initShadowDOM() {
    if (!document.body || document.getElementById("friday-extension-host")) return;

    containerDiv = document.createElement("div");
    containerDiv.id = "friday-extension-host";
    document.body.appendChild(containerDiv);

    shadowRoot = containerDiv.attachShadow({ mode: "closed" });

    const link = document.createElement("link");
    link.rel = "stylesheet";
    link.href = chrome.runtime.getURL("styles.css");
    shadowRoot.appendChild(link);

    createToggleHandle();
    createSidebar();

    try {
        chrome.runtime.sendMessage({ action: "get_connection_status" }, (response) => {
            if (chrome.runtime.lastError) {
                updateConnectionUI(false);
                return;
            }
            if (response) {
                updateConnectionUI(response.status);
            }
        });
    } catch (_e) {
        stopTrackingIntervals();
    }
}

function createToggleHandle() {
    handleElement = document.createElement("div");
    handleElement.className = "friday-toggle-handle disconnected";
    handleElement.innerHTML = `
        <div class="status-dot"></div>
        ${getIconSvg("hub", 24)}
    `;
    handleElement.onclick = () => toggleSidebar();
    shadowRoot.appendChild(handleElement);
}

function createSidebar() {
    sidebarElement = document.createElement("div");
    sidebarElement.className = "friday-sidebar";

    sidebarElement.innerHTML = `
        <div class="friday-sidebar-header">
            <button class="friday-refresh-btn" id="friday-refresh-data" title="Refresh Telemetry">
                ${getIconSvg("refresh", 20)}
            </button>
            <div class="friday-brand" style="margin-right: auto; margin-left: 12px;">
                <span class="friday-logo">FRIDAY</span>
                <div class="friday-conn-badge disconnected" id="friday-conn-badge">
                    <div class="friday-conn-dot"></div>
                    <span class="friday-conn-label" id="friday-conn-label">Offline</span>
                </div>
            </div>
            <button class="friday-close-btn" id="friday-close-sidebar">
                ${getIconSvg("close", 20)}
            </button>
        </div>

        <div class="friday-tabs">
            <button class="friday-tab-btn active" id="tab-btn-sense">
                ${getIconSvg("sensors", 18)}
                Sense
            </button>
            <button class="friday-tab-btn" id="tab-btn-continuity">
                ${getIconSvg("sync", 18)}
                Continuity
            </button>
        </div>

        <div class="friday-content-pane" id="friday-content-pane"></div>
    `;

    shadowRoot.appendChild(sidebarElement);
    shadowRoot.getElementById("friday-close-sidebar").onclick = () => toggleSidebar(false);

    const refreshBtn = shadowRoot.getElementById("friday-refresh-data");
    if (refreshBtn) {
        refreshBtn.onclick = () => {
            refreshBtn.classList.add("spinning");
            loadBackendData(() => {
                renderActivePane();
                setTimeout(() => refreshBtn.classList.remove("spinning"), 800);
            });
        };
    }

    shadowRoot.getElementById("tab-btn-sense").onclick = () => switchTab('sense');
    shadowRoot.getElementById("tab-btn-continuity").onclick = () => switchTab('continuity');

    switchTab('sense');
}

function renderActivePane() {
    if (!shadowRoot) return;
    const contentPane = shadowRoot.getElementById("friday-content-pane");
    if (!contentPane) return;
    if (FRIDAY_STATE.activeTab === 'sense') {
        contentPane.innerHTML = renderSensePane();
    } else {
        contentPane.innerHTML = renderContinuityPane();
        setupContinuityHooks();
    }
}

function loadBackendData(callback) {
    try {
        chrome.runtime.sendMessage({ action: "fetch_telemetry_data" }, (response) => {
            if (chrome.runtime.lastError) {
                fetchError = "Backend unreachable";
                backendData = null;
                if (callback) callback();
                return;
            }
            if (response && response.success && response.data && Object.keys(response.data).length > 0) {
                backendData = response.data;
                fetchError = null;
            } else {
                fetchError = "Backend unreachable";
                backendData = null;
            }
            if (callback) callback();
        });
    } catch (_e) {
        fetchError = "Extension reloaded — refresh page";
        backendData = null;
        stopTrackingIntervals();
        if (callback) callback();
    }
}

function toggleSidebar(forceOpen) {
    const shouldOpen = forceOpen !== undefined ? forceOpen : !FRIDAY_STATE.isOpen;
    FRIDAY_STATE.isOpen = shouldOpen;

    if (shouldOpen) {
        sidebarElement.classList.add("open");
        handleElement.style.right = "400px";
        switchTab(FRIDAY_STATE.activeTab);

        if (refreshInterval) clearInterval(refreshInterval);
        refreshInterval = setInterval(() => {
            if (FRIDAY_STATE.isOpen) {
                loadBackendData(() => renderActivePane());
            }
        }, 5000);
    } else {
        sidebarElement.classList.remove("open");
        handleElement.style.right = "0";
        if (refreshInterval) {
            clearInterval(refreshInterval);
            refreshInterval = null;
        }
    }
}

function updateConnectionUI(isConnected) {
    FRIDAY_STATE.isConnected = isConnected;
    if (handleElement && sidebarElement) {
        const badge = shadowRoot.getElementById("friday-conn-badge");
        const label = shadowRoot.getElementById("friday-conn-label");
        if (isConnected) {
            handleElement.classList.remove("disconnected");
            badge.classList.remove("disconnected");
            label.textContent = "Coupled";
        } else {
            handleElement.classList.add("disconnected");
            badge.classList.add("disconnected");
            label.textContent = "Offline";
        }
    }
}

function switchTab(tabName) {
    FRIDAY_STATE.activeTab = tabName;
    const contentPane = shadowRoot.getElementById("friday-content-pane");
    if (!contentPane) return;

    const senseTabBtn = shadowRoot.getElementById("tab-btn-sense");
    const continuityTabBtn = shadowRoot.getElementById("tab-btn-continuity");

    if (tabName === 'sense') {
        senseTabBtn.classList.add("active");
        continuityTabBtn.classList.remove("active");
    } else {
        senseTabBtn.classList.remove("active");
        continuityTabBtn.classList.add("active");
    }

    contentPane.innerHTML = `
        <div style="display:flex; justify-content:center; align-items:center; height:150px; font-family:var(--font-mono); font-size:12px; color:var(--color-secondary);">
            Synchronizing ambient telemetry...
        </div>
    `;

    loadBackendData(() => {
        if (FRIDAY_STATE.activeTab !== tabName) return;
        renderActivePane();
    });
}

function renderErrorPane(message) {
    return `
        <div class="friday-card-block bg-pink" style="border: 2px dashed var(--color-error); text-align: center; padding: 32px 20px;">
            <div style="font-size: 48px; margin-bottom: 16px; color: var(--color-error); display: flex; justify-content: center; align-items: center;">
                ${getIconSvg("pending", 48)}
            </div>
            <div class="friday-card-title" style="color: var(--color-error); font-size: 20px; font-weight: 900; word-break: break-all;">${escapeHtml(message)}</div>
            <p class="friday-card-body" style="margin-bottom: 0; opacity: 0.8; text-align: center;">
                The telemetry hub could not be reached. Ambient sync streams are offline.
            </p>
        </div>
    `;
}

function renderSensePane() {
    if (fetchError || !backendData) {
        return renderErrorPane(fetchError || "Hub unreachable");
    }

    const rawStress = backendData.stressScore;
    const hasStress = typeof rawStress === 'number' && Number.isFinite(rawStress);
    const stressScore = hasStress ? Math.max(0, Math.min(100, Math.round(rawStress))) : null;
    const stressDisplay = hasStress ? String(stressScore) : '--';
    const stressState = !hasStress ? "No data" : (stressScore >= FRIDAY_FOCUS_SHIELD_THRESHOLD ? "High Load" : "Balanced");
    const stressClass = hasStress && stressScore >= FRIDAY_FOCUS_SHIELD_THRESHOLD ? "bg-navy" : "bg-mint";

    const rawFocus = backendData.focusEfficiency;
    const hasFocus = typeof rawFocus === 'number' && Number.isFinite(rawFocus);
    const focusEfficiency = hasFocus ? Math.max(0, Math.min(100, Math.round(rawFocus))) : null;

    let activeTaskHTML = "";
    if (backendData.activeTask) {
        const t = backendData.activeTask;
        const total = Math.max(1, Math.min(10, Number(t.totalSegments) || 5));
        const active = Math.max(0, Math.min(total, Number(t.activeSegments) || 0));
        let segmentsHTML = "";
        for (let i = 0; i < total; i++) {
            segmentsHTML += `<div class="friday-segment ${i < active ? 'active' : ''}"></div>`;
        }

        let checklistHTML = "";
        if (Array.isArray(t.checklist) && t.checklist.length > 0) {
            checklistHTML = `
                <div class="friday-checklist">
                    ${t.checklist.map((item) => `
                        <div class="friday-check-item ${item.completed ? 'checked' : ''}">
                            ${getIconSvg(item.completed ? "check_circle" : "pending", 16)}
                            <span>${escapeHtml(item.name || '')}</span>
                        </div>
                    `).join('')}
                </div>
            `;
        }

        const pct = Number.isFinite(Number(t.completionPct)) ? Math.max(0, Math.min(100, Math.round(Number(t.completionPct)))) : 0;
        activeTaskHTML = `
            <div class="friday-card-block bg-lilac">
                <span class="friday-card-eyebrow">Active Task Pipeline</span>
                <div class="friday-card-title" style="font-size: 18px; display: flex; align-items: center; justify-content: space-between;">
                    <span>${escapeHtml(t.title || '')}</span>
                    ${getIconSvg("alt_route", 20)}
                </div>
                <div style="display: flex; justify-content: space-between; margin: 12px 0 6px 0; font-family: var(--font-mono); font-size: 10px;">
                    <span style="color: rgba(0,0,0,0.6);">${pct}% Complete</span>
                    <span style="font-weight: 700;">${escapeHtml(t.timeLeft || '')}</span>
                </div>
                <div class="friday-segments-track">${segmentsHTML}</div>
                ${checklistHTML}
            </div>
        `;
    }

    return `
        <div class="friday-card-block ${stressClass}">
            <span class="friday-card-eyebrow">Emotional State</span>
            <div class="friday-metric-row">
                <div class="friday-metric-value-container">
                    <span class="friday-metric-value" id="current-stress-val">${stressDisplay}</span>
                    <span class="friday-metric-scale">/100</span>
                </div>
                <div class="friday-state-badge">${escapeHtml(stressState)}</div>
            </div>
            <div class="friday-progress-container" style="margin-top: 12px;">
                <div class="friday-progress-track">
                    <div class="friday-progress-fill" style="width: ${hasStress ? stressScore : 0}%"></div>
                </div>
                <span class="friday-progress-pct">${hasStress ? `${stressScore}%` : 'no data'}</span>
            </div>
        </div>

        <div class="friday-card-block bg-mint">
            <span class="friday-card-eyebrow">Cognitive Load</span>
            <div class="friday-card-title" style="font-size: 16px; margin-bottom: 12px; display: flex; align-items: center; gap: 8px;">
                ${getIconSvg("psychology", 18)}
                Focus Analytics
            </div>
            <span class="friday-graph-label" style="display: block; margin-bottom: 6px;">Focus Efficiency</span>
            <div class="friday-progress-container">
                <div class="friday-progress-track">
                    <div class="friday-progress-fill" style="width: ${hasFocus ? focusEfficiency : 0}%"></div>
                </div>
                <span class="friday-progress-pct">${hasFocus ? `${focusEfficiency}%` : 'no data'}</span>
            </div>
        </div>

        ${activeTaskHTML}
    `;
}

function renderContinuityPane() {
    if (fetchError || !backendData) {
        return renderErrorPane(fetchError || "Hub unreachable");
    }

    let mediaHandoffHTML = "";
    if (backendData.mediaHandoff) {
        const m = backendData.mediaHandoff;
        const mins = Math.floor((Number(m.playback_timestamp_seconds) || 0) / 60);
        mediaHandoffHTML = `
            <div class="friday-card-block bg-coral" style="border: 1px solid rgba(0,0,0,0.06); margin-bottom: 8px;">
                <span class="friday-card-eyebrow" style="color: rgba(0,0,0,0.7); display: flex; align-items: center; gap: 6px;">
                    ${getIconSvg("play_circle", 14)}
                    Resume Media Flow
                </span>
                <div class="friday-card-title" style="font-size: 16px;">${escapeHtml(m.title || 'Active YouTube Session')}</div>
                <p class="friday-card-body" style="font-size: 12px; margin-bottom: 16px;">
                    Pick up watching on timestamp ${mins}m.
                </p>
                <button class="friday-pill-btn primary" id="sidebar-resume-youtube" style="width: 100%; height: 38px;">
                    Resume Workstream
                </button>
            </div>
        `;
    }

    let activeReadingHTML = "";
    if (backendData.activeReading) {
        const r = backendData.activeReading;
        const hasPct = typeof r.completionPct === 'number' && Number.isFinite(r.completionPct);
        const pct = hasPct ? Math.max(0, Math.min(100, Math.round(r.completionPct))) : null;
        const progressBlock = hasPct
            ? `
                <div class="friday-progress-container" style="margin-bottom: 20px;">
                    <div class="friday-progress-track">
                        <div class="friday-progress-fill" style="width: ${pct}%"></div>
                    </div>
                    <span class="friday-progress-pct" style="font-size: 13px;">${pct}%</span>
                </div>
              `
            : '';

        activeReadingHTML = `
            <div class="friday-card-block bg-cream">
                <span class="friday-card-eyebrow">Active Reading</span>
                <div class="friday-card-title">${escapeHtml(r.title || '')}</div>
                <p class="friday-card-body">${escapeHtml(r.timeLabel || '')}</p>
                ${progressBlock}
                <button class="friday-pill-btn primary" id="btn-continue-hub">
                    <span>Continue in Hub</span>
                    ${getIconSvg("arrow_forward", 16)}
                </button>
            </div>
        `;
    }

    let pendingStatesHTML = "";
    if (Array.isArray(backendData.pendingStates) && backendData.pendingStates.length > 0) {
        const items = backendData.pendingStates;
        pendingStatesHTML = `
            <div>
                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px;">
                    <span class="friday-graph-label">Pending States</span>
                    <span class="friday-conn-label" style="text-transform: none;">${items.length} items</span>
                </div>
                <div class="friday-bookmarks-list">
                    ${items.map((item, idx) => `
                        <div class="friday-bookmark-card ${idx % 2 === 0 ? 'bg-mint' : 'bg-coral'}">
                            <div class="friday-bookmark-left">
                                ${getIconSvg(item.type || "drafts", 20)}
                                <div class="friday-bookmark-details">
                                    <span class="friday-bookmark-name">${escapeHtml(item.name || '')}</span>
                                    <span class="friday-bookmark-status">${escapeHtml(item.status || '')}</span>
                                </div>
                            </div>
                            <button class="friday-bookmark-btn" id="resume-bookmark-${idx}">RESUME</button>
                        </div>
                    `).join('')}
                </div>
            </div>
        `;
    }

    let recentAppsHTML = "";
    if (Array.isArray(backendData.recentApps) && backendData.recentApps.length > 0) {
        const apps = backendData.recentApps;
        recentAppsHTML = `
            <div>
                <span class="friday-graph-label" style="display: block; margin-bottom: 12px;">Recent Apps</span>
                <div class="friday-apps-grid">
                    ${apps.map((app) => `
                        <div class="friday-app-card">
                            <div class="friday-app-icon-container" style="color: ${sanitizeHexColor(app.color, '#000000')};">
                                ${getIconSvg(app.icon || "category", 24)}
                            </div>
                            <div>
                                <span class="friday-app-name">${escapeHtml(app.name || '')}</span>
                                <span class="friday-app-time" style="display: block; margin-top: 2px;">${escapeHtml(app.time || '')}</span>
                            </div>
                        </div>
                    `).join('')}
                </div>
            </div>
        `;
    }

    let recentTabsHTML = "";
    if (Array.isArray(backendData.recentTabs) && backendData.recentTabs.length > 0) {
        const tabs = backendData.recentTabs.slice(0, 3);
        recentTabsHTML = `
            <div>
                <div style="display: flex; align-items: center; gap: 8px; margin-bottom: 12px;">
                    <span class="friday-graph-label">Recent Sites</span>
                    <span style="font-size: 9px; font-family: var(--font-mono); font-weight: 700; padding: 2px 7px; border-radius: 99px; background: rgba(98,0,238,0.1); color: #6200EE; letter-spacing: 0.5px;">DEVICE SWITCH</span>
                </div>
                <div class="friday-tabs-list">
                    ${tabs.map((tab, idx) => {
                        const safeHref = sanitizeHttpUrl(tab.link);
                        return `
                        <a class="friday-tab-card" ${safeHref ? `href="${escapeHtml(safeHref)}" target="_blank" rel="noopener noreferrer"` : ''} style="${idx === 0 ? 'border: 1.5px solid rgba(98,0,238,0.25); background: rgba(98,0,238,0.04);' : ''}">
                            ${getIconSvg("language", 18)}
                            <div class="friday-tab-card-content">
                                <span class="friday-tab-title">${escapeHtml(tab.title || '')}</span>
                                <span class="friday-tab-url">${escapeHtml(tab.url || '')}</span>
                            </div>
                            <div style="display: flex; flex-direction: column; align-items: flex-end; gap: 4px; flex-shrink: 0;">
                                ${idx === 0 ? `<span style="font-size: 8px; font-family: var(--font-mono); font-weight: 700; padding: 2px 6px; border-radius: 99px; background: rgba(98,0,238,0.15); color: #6200EE; letter-spacing: 0.5px; white-space: nowrap;">LEFT OPEN</span>` : ''}
                                ${getIconSvg("open_in_new", 14)}
                            </div>
                        </a>
                        `;
                    }).join('')}
                </div>
            </div>
        `;
    }

    if (!mediaHandoffHTML && !activeReadingHTML && !pendingStatesHTML && !recentAppsHTML && !recentTabsHTML) {
        return `
            <div class="friday-card-block" style="text-align: center; padding: 48px 24px; color: rgba(0,0,0,0.45); display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 16px; border: 1px dashed rgba(0,0,0,0.12); border-radius: 12px; margin-top: 20px; background: rgba(0,0,0,0.01);">
                <div style="background: rgba(0, 0, 0, 0.05); padding: 12px; border-radius: 50%; display: flex; align-items: center; justify-content: center; color: #6200EE;">
                    ${getIconSvg("sync", 28)}
                </div>
                <div style="font-weight: 700; font-size: 15px; color: rgba(0,0,0,0.7); letter-spacing: -0.3px;">All Caught Up!</div>
                <p style="font-size: 12px; margin: 0; line-height: 1.5; color: rgba(0,0,0,0.5); max-width: 200px;">
                    No pending handoffs or recent activities detected. FRIDAY is coupled with your phone.
                </p>
            </div>
        `;
    }

    return `
        ${recentTabsHTML}
        ${mediaHandoffHTML}
        ${activeReadingHTML}
        ${pendingStatesHTML}
        ${recentAppsHTML}
    `;
}

function buildYoutubeUrl(videoId, timestampSec) {
    if (!videoId || typeof videoId !== 'string') return null;
    const cleanId = videoId.trim();
    if (!/^[a-zA-Z0-9_-]{4,32}$/.test(cleanId)) return null;
    const ts = Math.max(0, Math.floor(Number(timestampSec) || 0));
    return `https://www.youtube.com/watch?v=${encodeURIComponent(cleanId)}&t=${ts}s`;
}

function setupContinuityHooks() {
    if (fetchError || !backendData) return;

    const resumeYoutubeBtn = shadowRoot.getElementById("sidebar-resume-youtube");
    if (resumeYoutubeBtn && backendData.mediaHandoff) {
        resumeYoutubeBtn.onclick = () => {
            const data = backendData.mediaHandoff;
            const ytUrl = buildYoutubeUrl(data.video_id, data.playback_timestamp_seconds);
            if (ytUrl) {
                safeOpenUrl(ytUrl);
                sendFeedback("MEDIA_HANDOFF_EXECUTED", { video_id: data.video_id });
            }
        };
    }

    const continueHubBtn = shadowRoot.getElementById("btn-continue-hub");
    if (continueHubBtn) {
        continueHubBtn.onclick = () => {
            const rawUrl = backendData.activeReading && backendData.activeReading.url;
            const opened = safeOpenUrl(rawUrl);
            if (opened) {
                sendFeedback("PAGE_HANDOFF_EXECUTED", { url: opened });
            }
        };
    }

    if (Array.isArray(backendData.pendingStates)) {
        backendData.pendingStates.forEach((item, idx) => {
            const btn = shadowRoot.getElementById(`resume-bookmark-${idx}`);
            if (btn) {
                btn.onclick = () => {
                    const opened = safeOpenUrl(item.link);
                    if (!opened) return;
                    if (item.type === "play_circle" || opened.includes("youtube.com")) {
                        let vid = "";
                        try {
                            vid = new URL(opened).searchParams.get("v") || "";
                        } catch (_e) {}
                        sendFeedback("MEDIA_HANDOFF_EXECUTED", { video_id: vid });
                    } else {
                        sendFeedback("PAGE_HANDOFF_EXECUTED", { url: opened });
                    }
                };
            }
        });
    }
}

chrome.runtime.onMessage.addListener((message, sender) => {
    if (sender && sender.id && sender.id !== chrome.runtime.id) {
        return;
    }
    if (!message || typeof message !== "object") return;

    initShadowDOM();

    switch (message.type) {
        case "MEDIA_HANDOFF":
            executeMediaHandoff(message.active_media);
            break;
        case "PAGE_HANDOFF":
            executePageHandoff(message.active_page);
            break;
        case "INTERRUPTION_SHIELD":
            toggleFocusShield(message.stress_score);
            break;
        case "SHOW_CONTINUITY":
            showContinuityToast(message);
            break;
        case "TELEMETRY_UPDATE":
            if (FRIDAY_STATE.isOpen) {
                loadBackendData(() => renderActivePane());
            }
            break;
        case "TOGGLE_SIDEBAR":
            toggleSidebar();
            break;
        case "CONNECTION_STATUS":
            updateConnectionUI(Boolean(message.status));
            break;
        case "PENDING_HANDOFF":
            injectHandoffPrompt(message);
            break;
        case "DISMISS_HANDOFF_OVERLAY":
            if (handoffTimeoutId) {
                clearTimeout(handoffTimeoutId);
                handoffTimeoutId = null;
            }
            if (shadowRoot) {
                const existing = shadowRoot.querySelector(".friday-handoff-overlay");
                if (existing) dismissHandoffCard(existing);
            }
            break;
        default:
            break;
    }
});

let lastHandoffVideoId = null;
let lastHandoffTimestamp = -1;

function dismissToast(toast) {
    toast.style.transform = "translateX(120%)";
    toast.style.opacity = "0";
    setTimeout(() => toast.remove(), 300);
}

function executeMediaHandoff(mediaData) {
    if (!mediaData) return;
    if (FRIDAY_STATE.isOpen && FRIDAY_STATE.activeTab === 'continuity') {
        switchTab('continuity');
    }

    const ts = Number(mediaData.playback_timestamp_seconds) || 0;
    if (mediaData.video_id === lastHandoffVideoId && Math.abs(ts - lastHandoffTimestamp) < 10) {
        return;
    }
    lastHandoffVideoId = mediaData.video_id;
    lastHandoffTimestamp = ts;

    if (mediaData.provider === "youtube") {
        const ytUrl = buildYoutubeUrl(mediaData.video_id, ts);
        if (!ytUrl) return;

        const toast = document.createElement("div");
        toast.className = "friday-toast";
        toast.innerHTML = `
            <div class="friday-toast-header">
                ${getIconSvg("play_circle", 20)}
                Bridge Active Playback
            </div>
            <div class="friday-toast-body">
                Resume the video lecture you left off watching on your mobile device at ${Math.floor(ts / 60)}m?
            </div>
            <div class="friday-toast-actions">
                <button class="friday-toast-btn secondary" data-action="dismiss">Dismiss</button>
                <button class="friday-toast-btn primary" data-action="accept">Bridge Stream</button>
            </div>
        `;

        shadowRoot.appendChild(toast);

        toast.querySelector('[data-action="accept"]').onclick = () => {
            safeOpenUrl(ytUrl);
            sendFeedback("MEDIA_HANDOFF_EXECUTED", { video_id: mediaData.video_id });
            dismissToast(toast);
        };

        toast.querySelector('[data-action="dismiss"]').onclick = () => dismissToast(toast);

        setTimeout(() => {
            if (toast.parentNode) dismissToast(toast);
        }, 12000);
    }
}

let lastHandoffUrl = null;

function executePageHandoff(pageData) {
    if (!pageData) return;
    if (FRIDAY_STATE.isOpen && FRIDAY_STATE.activeTab === 'continuity') {
        switchTab('continuity');
    }

    const safeUrl = sanitizeHttpUrl(pageData.url);
    if (!safeUrl || safeUrl === lastHandoffUrl) {
        return;
    }
    lastHandoffUrl = safeUrl;

    const toast = document.createElement("div");
    toast.className = "friday-toast";
    toast.innerHTML = `
        <div class="friday-toast-header">
            ${getIconSvg("description", 20)}
            Resume Reading Page
        </div>
        <div class="friday-toast-body">
            Resume reading the document you left open on your mobile device: "${escapeHtml(pageData.title || 'Active Webpage')}"?
        </div>
        <div class="friday-toast-actions">
            <button class="friday-toast-btn secondary" data-action="dismiss">Dismiss</button>
            <button class="friday-toast-btn primary" data-action="accept">Open Page</button>
        </div>
    `;

    shadowRoot.appendChild(toast);

    toast.querySelector('[data-action="accept"]').onclick = () => {
        safeOpenUrl(safeUrl);
        sendFeedback("PAGE_HANDOFF_EXECUTED", { url: safeUrl });
        dismissToast(toast);
    };

    toast.querySelector('[data-action="dismiss"]').onclick = () => dismissToast(toast);

    setTimeout(() => {
        if (toast.parentNode) dismissToast(toast);
    }, 12000);
}

let handoffTimeoutId = null;

function injectHandoffPrompt(handoffData) {
    if (!shadowRoot) return;

    const existing = shadowRoot.querySelector(".friday-handoff-overlay");
    if (existing) existing.remove();

    const userId = handoffData.user_id || "device";
    const items = Array.isArray(handoffData.items) && handoffData.items.length > 0
        ? handoffData.items
        : [
              {
                  title: handoffData.active_page?.title || "Active Web Session",
                  url: handoffData.active_page?.url || "",
                  app: handoffData.active_app || "com.android.chrome",
                  type: "Web Session"
              }
          ];

    const overlay = document.createElement("div");
    overlay.className = "friday-handoff-overlay";
    overlay.style.cssText = `
        position: fixed;
        top: 20px;
        right: 20px;
        z-index: 2147483647;
        width: 390px;
        animation: fridayHandoffCardSlideIn 0.4s cubic-bezier(0.16, 1, 0.3, 1) forwards;
        opacity: 0;
        transform: translateX(40px) scale(0.96);
        font-family: 'Inter', 'Segoe UI', system-ui, sans-serif;
    `;

    let itemsHtml = "";
    items.forEach((item) => {
        let iconBg = "#4285F4";
        let iconSvg = `<svg width="12" height="12" viewBox="0 0 24 24" fill="#fff"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-1 17.93c-3.95-.49-7-3.85-7-7.93 0-.62.08-1.21.21-1.79L9 15v1c0 1.1.9 2 2 2v1.93zm6.9-2.54c-.26-.81-1-1.39-1.9-1.39h-1v-3c0-.55-.45-1-1-1H8v-2h2c.55 0 1-.45 1-1V7h2c1.1 0 2-.9 2-2v-.41c2.93 1.19 5 4.06 5 7.41 0 2.08-.8 3.97-2.1 5.39z"/></svg>`;

        const app = item.app || "";
        if (app.includes("whatsapp")) {
            iconBg = "#25D366";
            iconSvg = `<svg width="12" height="12" viewBox="0 0 24 24" fill="#fff"><path d="M.057 24l1.687-6.163c-1.041-1.804-1.588-3.849-1.587-5.946C.06 5.348 5.397.01 12.008.01c3.202.001 6.212 1.246 8.477 3.514 2.266 2.268 3.507 5.28 3.505 8.484-.004 6.657-5.34 11.997-11.953 11.997-2.005-.001-3.973-.502-5.717-1.458L0 24zm6.59-4.846c1.6.95 3.16 1.449 4.825 1.451 5.436 0 9.859-4.42 9.863-9.86.002-2.634-1.02-5.111-2.88-6.973-1.86-1.863-4.337-2.887-6.971-2.889-5.442 0-9.866 4.422-9.87 9.862-.001 1.761.472 3.482 1.368 5.021L1.87 21.057l5.223-1.378c.007-.005.01-.005.018-.01-.013.003-.02.007-.022.012z"/></svg>`;
        } else if (app.includes("gmail") || app.includes("gm")) {
            iconBg = "#EA4335";
            iconSvg = `<svg width="12" height="12" viewBox="0 0 24 24" fill="#fff"><path d="M20 4H4c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2zm0 4l-8 5-8-5V6l8 5 8-5v2z"/></svg>`;
        } else if (app.includes("sbrowser") || app.includes("samsung")) {
            iconBg = "#0A84FF";
            iconSvg = `<svg width="12" height="12" viewBox="0 0 24 24" fill="#fff"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15.5h-2v-2h2v2zm0-4h-2V7h2v6.5z"/></svg>`;
        }

        const safeUrl = sanitizeHttpUrl(item.url) || "";
        const title = escapeHtml(item.title || "Untitled Session");
        const itemType = escapeHtml(item.type || "Application");

        itemsHtml += `
            <div class="fh-item" data-url="${escapeHtml(safeUrl)}" style="display: flex; align-items: center; justify-content: space-between; border: 2px solid #000; padding: 10px; margin-bottom: 8px; background: #fff; border-radius: 4px; box-shadow: 2px 2px 0 #000;">
                <div style="display: flex; align-items: center; gap: 8px; overflow: hidden; flex: 1;">
                    <div style="background: ${iconBg}; width: 26px; height: 26px; border: 1.5px solid #000; display: flex; align-items: center; justify-content: center; flex-shrink: 0; border-radius: 4px;">
                        ${iconSvg}
                    </div>
                    <div style="display: flex; flex-direction: column; overflow: hidden; text-align: left;">
                        <span style="font-size: 9px; font-weight: 700; color: #666; text-transform: uppercase; letter-spacing: 0.5px; line-height: 1;">${itemType}</span>
                        <span style="font-size: 12px; font-weight: 800; color: #000; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 220px; margin-top: 2px;">${title}</span>
                    </div>
                </div>
                <button class="fh-item-open-btn" data-url="${escapeHtml(safeUrl)}" style="background: #eef1f6; border: 1.5px solid #000; font-family: 'JetBrains Mono', monospace; font-size: 9px; font-weight: 700; padding: 4px 8px; cursor: pointer; border-radius: 2px; box-shadow: 1.5px 1.5px 0 #000;">OPEN</button>
            </div>
        `;
    });

    overlay.innerHTML = `
        <style>
            @keyframes fridayHandoffCardSlideIn {
                to { opacity: 1; transform: translateX(0) scale(1); }
            }
            @keyframes fridayHandoffPulse {
                0%, 100% { opacity: 1; }
                50% { opacity: 0.5; }
            }
            .fh-card { background: #FFFFFF; border: 3px solid #000000; box-shadow: 6px 6px 0px #000000; padding: 0; overflow: hidden; }
            .fh-header { background: #1a1a1a; padding: 10px 16px; display: flex; align-items: center; gap: 8px; }
            .fh-pulse { width: 8px; height: 8px; background: #D6FF3D; border-radius: 50%; animation: fridayHandoffPulse 1.5s infinite; }
            .fh-header-text { font-family: 'JetBrains Mono', monospace; font-size: 11px; font-weight: 700; color: #D6FF3D; letter-spacing: 0.8px; text-transform: uppercase; }
            .fh-body { padding: 16px; }
            .fh-tag { display: inline-block; background: #C6BFFF; border: 1.5px solid #000000; padding: 3px 8px; font-family: 'JetBrains Mono', monospace; font-size: 10px; font-weight: 700; letter-spacing: 0.5px; margin-bottom: 10px; }
            .fh-title { margin: 0 0 6px 0; font-size: 16px; font-weight: 800; color: #000000; line-height: 1.25; }
            .fh-desc { margin: 0 0 14px 0; font-size: 13px; color: #555555; line-height: 1.45; }
            .fh-actions { display: flex; gap: 10px; }
            .fh-btn { flex: 1; font-family: 'JetBrains Mono', monospace; font-weight: 700; font-size: 12px; padding: 10px 8px; border: 2.5px solid #000000; cursor: pointer; text-align: center; box-shadow: 3px 3px 0px #000; text-transform: uppercase; letter-spacing: 0.3px; }
            .fh-btn-restore { background: #D6FF3D; color: #000; }
            .fh-btn-dismiss { background: #f0f0f0; color: #000; }
        </style>

        <div class="fh-card">
            <div class="fh-header">
                <div class="fh-pulse"></div>
                <span class="fh-header-text">Cross-Device Handoff Primed</span>
            </div>
            <div class="fh-body">
                <div class="fh-tag">SAMSUNG WORKSPACE CONTINUITY</div>
                <h3 class="fh-title">Resume Active Workspaces?</h3>
                <p class="fh-desc">FRIDAY detected that your Samsung phone went offline. Pick a workflow or restore the entire session.</p>
                <div class="fh-items-container" style="max-height: 240px; overflow-y: auto; margin-bottom: 16px; padding-right: 4px;">
                    ${itemsHtml}
                </div>
                <div class="fh-actions">
                    <button class="fh-btn fh-btn-dismiss" id="friday-handoff-dismiss">Dismiss</button>
                    <button class="fh-btn fh-btn-restore" id="friday-handoff-restore">✔ Restore All</button>
                </div>
            </div>
        </div>
    `;

    shadowRoot.appendChild(overlay);

    overlay.querySelectorAll(".fh-item-open-btn").forEach((btn) => {
        btn.addEventListener("click", (e) => {
            e.stopPropagation();
            const opened = safeOpenUrl(btn.getAttribute("data-url"));
            if (opened) {
                sendFeedback("HANDOFF_ITEM_RESTORED", { url: opened, user_id: userId });
            }
        });
    });

    overlay.querySelector("#friday-handoff-restore").addEventListener("click", () => {
        items.forEach((item) => safeOpenUrl(item.url));
        sendFeedback("HANDOFF_ALL_RESTORED", { count: items.length, user_id: userId });
        dismissHandoffCard(overlay);
    });

    overlay.querySelector("#friday-handoff-dismiss").addEventListener("click", () => {
        sendFeedback("HANDOFF_DISMISSED", { user_id: userId });
        dismissHandoffCard(overlay);
    });

    if (handoffTimeoutId) {
        clearTimeout(handoffTimeoutId);
    }
    handoffTimeoutId = setTimeout(() => {
        handoffTimeoutId = null;
        if (overlay.parentNode) {
            sendFeedback("HANDOFF_IGNORED", { user_id: userId });
            dismissHandoffCard(overlay);
        }
    }, 30000);
}

function dismissHandoffCard(overlay) {
    if (handoffTimeoutId) {
        clearTimeout(handoffTimeoutId);
        handoffTimeoutId = null;
    }
    overlay.style.transition = "opacity 0.3s, transform 0.3s";
    overlay.style.opacity = "0";
    overlay.style.transform = "translateX(40px) scale(0.96)";
    setTimeout(() => overlay.remove(), 350);
}

function ensureHostDesaturateStyle() {
    if (document.getElementById("friday-desaturate-host-style")) return;
    const styleEl = document.createElement("style");
    styleEl.id = "friday-desaturate-host-style";
    styleEl.textContent = "body.friday-desaturate-mode { filter: grayscale(0.8) contrast(0.95); transition: filter 0.6s ease-in-out; }";
    (document.head || document.documentElement).appendChild(styleEl);
}

function toggleFocusShield(rawStressScore) {
    const stressScore = Number(rawStressScore);
    if (!Number.isFinite(stressScore)) return;
    const clampedScore = Math.max(0, Math.min(100, Math.round(stressScore)));

    if (clampedScore >= FRIDAY_FOCUS_SHIELD_THRESHOLD) {
        ensureHostDesaturateStyle();
        if (document.body) {
            document.body.classList.add("friday-desaturate-mode");
        }
        if (shieldBanner) return;

        shieldBanner = document.createElement("div");
        shieldBanner.id = "friday-focus-shield-banner";
        shieldBanner.innerHTML = `
            <span class="dot"></span>
            <span class="text">Focus Preservation Active (User Stress Index: ${clampedScore}%) — Focus Mode suggested.</span>
        `;

        shadowRoot.appendChild(shieldBanner);

        const existingCard = shadowRoot.getElementById("friday-cognitive-fatigue-card");
        if (!existingCard) {
            const card = document.createElement("div");
            card.id = "friday-cognitive-fatigue-card";
            card.style.cssText = `
                position: fixed;
                top: 60px;
                left: 50%;
                transform: translateX(-50%);
                width: 420px;
                background: #FFF9E3;
                border: 3px solid #000;
                box-shadow: 6px 6px 0px #000;
                padding: 20px;
                z-index: 2147483647;
                font-family: 'Inter', 'Segoe UI', sans-serif;
            `;

            card.innerHTML = `
                <div style="display: flex; align-items: center; gap: 8px; margin-bottom: 12px;">
                    <div style="background: #FF8C70; width: 10px; height: 10px; border-radius: 50%; border: 1.5px solid #000;"></div>
                    <span style="font-family: 'JetBrains Mono', monospace; font-size: 11px; font-weight: 800; text-transform: uppercase; color: #000;">Cognitive Overload Warning</span>
                </div>
                <div style="font-size: 18px; font-weight: 900; color: #000; margin-bottom: 8px; letter-spacing: -0.5px;">Cognitive Fatigue Detected</div>
                <p style="font-size: 13px; color: #333; margin: 0 0 16px 0; line-height: 1.45; font-weight: 500;">
                    Your stress index is elevated at ${clampedScore}%. Interruption Shield banner active — enable Focus Mode on your phone to mute notifications.
                </p>
                <div style="display: flex; gap: 12px;">
                    <button id="focus-btn-dismiss" style="flex: 1; font-family: 'JetBrains Mono', monospace; font-size: 11px; font-weight: 700; padding: 10px; border: 2.5px solid #000; background: #fff; cursor: pointer; box-shadow: 3px 3px 0px #000;">DISMISS</button>
                    <button id="focus-btn-optin" style="flex: 1; font-family: 'JetBrains Mono', monospace; font-size: 11px; font-weight: 700; padding: 10px; border: 2.5px solid #000; background: #D6FF3D; cursor: pointer; box-shadow: 3px 3px 0px #000;">OPT-IN</button>
                </div>
            `;
            shadowRoot.appendChild(card);

            card.querySelector("#focus-btn-optin").onclick = () => {
                sendRawMessage({ action_id: "focus_shield_auto", user_reaction: "helpful" });
                card.remove();
            };

            card.querySelector("#focus-btn-dismiss").onclick = () => {
                sendRawMessage({ action_id: "focus_shield_auto", user_reaction: "dismissed" });
                card.remove();
            };
        }
    } else {
        if (shieldBanner) {
            shieldBanner.remove();
            shieldBanner = null;
        }
        const existingCard = shadowRoot.getElementById("friday-cognitive-fatigue-card");
        if (existingCard) existingCard.remove();
        if (document.body) {
            document.body.classList.remove("friday-desaturate-mode");
        }
    }
}

function sendRawMessage(data) {
    try {
        chrome.runtime.sendMessage({ action: "send_to_backend", data }, () => {
            if (chrome.runtime.lastError) {
                // Ignore transient SW wake errors
            }
        });
    } catch (_e) {
        stopTrackingIntervals();
    }
}

function sendFeedback(eventType, trackingMetadata) {
    sendRawMessage({
        type: "USER_FEEDBACK_LOOP",
        event: eventType,
        timestamp: new Date().toISOString(),
        metadata: trackingMetadata
    });
}

function showContinuityToast(message) {
    const toast = document.createElement("div");
    toast.className = "friday-toast";

    const content = message.content || {};
    const rawTitle = content.title || "FRIDAY Suggestion";
    const bodyText = content.message || "";
    const condition = content.condition || message.condition || "";

    const isDeviceSwitchLeftover =
        rawTitle.toLowerCase().includes("leftover") ||
        rawTitle.toLowerCase().includes("left open");
    const title = isDeviceSwitchLeftover ? "Device Switch · Leftover" : rawTitle;

    let iconName = "psychology";
    if (isDeviceSwitchLeftover) {
        iconName = "sync";
    } else if (condition === "high_stress" || condition === "burnout_risk") {
        iconName = "shield";
    } else if (condition === "notification_overload") {
        iconName = "notifications";
    }

    toast.innerHTML = `
        <div class="friday-toast-header">
            ${getIconSvg(iconName, 20)}
            ${escapeHtml(title)}
        </div>
        <div class="friday-toast-body">
            ${escapeHtml(bodyText)}
        </div>
        <div class="friday-toast-actions">
            <button class="friday-toast-btn secondary" data-action="dismiss">Dismiss</button>
            <button class="friday-toast-btn primary" data-action="accept">Helpful</button>
        </div>
    `;

    shadowRoot.appendChild(toast);

    toast.querySelector('[data-action="accept"]').onclick = () => {
        sendRawMessage({ action_id: message.action_id, user_reaction: "helpful" });
        if (message.url) safeOpenUrl(message.url);
        dismissToast(toast);
    };

    toast.querySelector('[data-action="dismiss"]').onclick = () => {
        sendRawMessage({ action_id: message.action_id, user_reaction: "dismissed" });
        dismissToast(toast);
    };

    setTimeout(() => {
        if (toast.parentNode) {
            sendRawMessage({ action_id: message.action_id, user_reaction: "ignored" });
            dismissToast(toast);
        }
    }, 15000);
}

let lastTrackedVideoId = null;
let lastTrackedTime = -1;
let lastTrackedIsPlaying = false;

function trackYouTubePlayback() {
    if (window.location.hostname.includes("youtube.com") && window.location.pathname.includes("watch")) {
        const videoElement = document.querySelector("video");
        const urlParams = new URLSearchParams(window.location.search);
        const videoId = urlParams.get("v");

        if (videoElement && videoId) {
            const currentTime = Math.floor(videoElement.currentTime);
            const isPlaying = !videoElement.paused && !videoElement.ended;
            const videoTitle = document.title.replace(" - YouTube", "");

            if (videoId !== lastTrackedVideoId || isPlaying !== lastTrackedIsPlaying || Math.abs(currentTime - lastTrackedTime) > 5) {
                lastTrackedVideoId = videoId;
                lastTrackedTime = currentTime;
                lastTrackedIsPlaying = isPlaying;

                sendRawMessage({
                    type: "LAPTOP_MEDIA_UPDATE",
                    active_media: {
                        provider: "youtube",
                        video_id: videoId,
                        title: videoTitle,
                        playback_timestamp_seconds: currentTime,
                        is_playing: isPlaying,
                        timestamp: Date.now()
                    }
                });
            }
        }
    }
}

let lastTrackedUrl = null;
const _SENSITIVE_HOST_RE = /(bank|chase|paypal|stripe|accounts\.google|login|signin|oauth|auth|1password|bitwarden|mail\.google)/i;

function sanitizePageForContinuity(rawHref) {
    try {
        const parsed = new URL(rawHref);
        if (parsed.protocol !== "http:" && parsed.protocol !== "https:") return null;
        if (_SENSITIVE_HOST_RE.test(parsed.hostname) || _SENSITIVE_HOST_RE.test(parsed.pathname)) {
            return null;
        }
        return `${parsed.origin}${parsed.pathname}`;
    } catch (_e) {
        return null;
    }
}

function trackPageContinuity(forceEmit = false) {
    if (document.hasFocus()) {
        const rawHref = window.location.href;
        if (rawHref.includes("youtube.com/watch")) return;
        const cleanUrl = sanitizePageForContinuity(rawHref);
        if (!cleanUrl) return;

        const pageTitle = document.title;
        if (forceEmit || cleanUrl !== lastTrackedUrl) {
            lastTrackedUrl = cleanUrl;

            sendRawMessage({
                type: "LAPTOP_PAGE_UPDATE",
                active_page: {
                    url: cleanUrl,
                    title: pageTitle,
                    timestamp: Date.now()
                }
            });
        }
    }
}

window.addEventListener("focus", () => trackPageContinuity(true));

youtubeTrackInterval = setInterval(trackYouTubePlayback, 2000);
pageTrackInterval = setInterval(trackPageContinuity, 2000);

initShadowDOM();

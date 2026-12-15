// The Trial Conduct A2UI catalog: the components the server's panels (Views.java) may use, besides the A2UI basic
// catalog (Column, Row, Text, Button). Components render into the light DOM, so the page's CSS (.tc-* rules) styles them.
// Plain JavaScript on top of the vendored renderer (vendor/a2ui/a2ui.min.js); no build step.
(() => {
  const { MessageProcessor, Catalog, CommonSchemas, basicCatalog, setMarkdownRenderer, A2uiLitElement, html, nothing, z } = window.A2UI;
  const CATALOG_ID = "https://trialconduct.com/a2ui/catalogs/trial-conduct/v1.json";

  // basic-catalog Text supports Markdown: render it like chat answers, sanitized
  if (window.marked && window.DOMPurify)
    setMarkdownRenderer(async (md, o) => DOMPurify.sanitize(o && o.renderMode === "block" ? marked.parse(md) : marked.parseInline(md)));

  const short = k => { const s = String(k ?? ""); const i = s.indexOf("|"); return i >= 0 ? s.slice(i + 1) : s; };
  const blank = v => v === null || v === undefined || v === "";
  const pretty = c => String(c ?? "").replace(/^(DEV|VISIT|QUERY|SER|AE)_/, "").replace(/_/g, " ").toLowerCase();

  // ---------------------------------------------------------------- drill-down: a metric card filters the panel's table or checklist
  // A filter is {all: true} (clear), {key, equals}, {key, blank: true} or {key, blank: false} (rows where it is set). The panel element keeps the active one, so a
  // table drawn after the click still picks it up.
  const panelOf = el => el.closest(".a2ui-panel");
  const matches = (f, row) => !f || f.all ? true : f.blank === true ? blank(row[f.key]) : f.blank === false ? !blank(row[f.key]) : String(row[f.key]) === String(f.equals);
  function drillable(el) {   // subscribes el.drill to its panel's drill-down; returns the unsubscribe function
    const panel = panelOf(el); if (!panel) return () => {};
    const on = e => { el.drill = e.detail && !e.detail.filter?.all ? e.detail : null; };
    panel.addEventListener("tc-drill", on);
    el.drill = panel._tcDrill || null;
    return () => panel.removeEventListener("tc-drill", on);
  }

  // ---------------------------------------------------------------- MetricCard
  const MetricCardApi = { name: "MetricCard", schema: z.object({
    label: CommonSchemas.DynamicString, value: CommonSchemas.DynamicValue,
    detail: CommonSchemas.DynamicString.optional(), tone: z.enum(["neutral", "ok", "warn", "err"]).optional(),
    filter: z.object({ all: z.boolean().optional(), key: z.string().optional(), equals: z.union([z.string(), z.boolean(), z.number()]).optional(),
      blank: z.boolean().optional() }).optional() }) };
  class MetricCard extends A2uiLitElement {
    static tagName = "tc-metric-card";
    static properties = { drill: { state: true } };
    api = MetricCardApi;
    connectedCallback() { super.connectedCallback(); this._off = drillable(this); }
    disconnectedCallback() { this._off?.(); super.disconnectedCallback(); }
    get uid() { return this._uid ??= Math.random().toString(36).slice(2, 10); }
    pick(p) {
      const panel = panelOf(this); if (!panel) return;
      const on = this.drill && this.drill.id === this.uid;
      const detail = on || p.filter.all ? { filter: { all: true } } : { id: this.uid, filter: p.filter, label: p.label };
      panel._tcDrill = detail.filter.all ? null : detail;
      panel.dispatchEvent(new CustomEvent("tc-drill", { detail }));
    }
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      const body = html`<div class="tc-metric-v">${p.value}</div><div class="tc-metric-l">${p.label}</div>${p.detail ? html`<div class="tc-metric-d">${p.detail}</div>` : nothing}`;
      if (!p.filter) return html`<div class="tc-metric ${p.tone || "neutral"}">${body}</div>`;
      const on = !!this.drill && this.drill.id === this.uid;
      return html`<button type="button" class="tc-metric tc-drill ${p.tone || "neutral"} ${on ? "on" : ""}" aria-pressed=${String(on)}
        title=${p.filter.all ? "Show every row" : on ? "Show every row again" : `Show only: ${p.label}`} @click=${() => this.pick(p)}>${body}</button>`;
    }
  }

  // ---------------------------------------------------------------- DataTable (sortable, filterable; a row click sends rowAction)
  const ColumnSchema = z.object({ key: z.string(), label: z.string(),
    type: z.enum(["text", "number", "date", "bool", "flag", "flagbool", "code", "subject", "status", "key", "long"]).optional() });
  const DataTableApi = { name: "DataTable", schema: z.object({
    title: CommonSchemas.DynamicString.optional(), columns: z.array(ColumnSchema), rows: CommonSchemas.DynamicValue,
    rowAction: z.object({ name: z.string(), keys: z.array(z.string()), study: z.string().optional() }).optional(),
    note: z.string().optional() }) };
  class DataTable extends A2uiLitElement {
    static tagName = "tc-data-table";
    static properties = { sortKey: { state: true }, sortDir: { state: true }, filter: { state: true }, limit: { state: true }, drill: { state: true } };
    api = DataTableApi;
    constructor() { super(); this.sortKey = null; this.sortDir = 1; this.filter = ""; this.limit = 25; this.drill = null; }
    connectedCallback() { super.connectedCallback(); this._off = drillable(this); }
    disconnectedCallback() { this._off?.(); super.disconnectedCallback(); }
    clearDrill() { const panel = panelOf(this); if (panel) { panel._tcDrill = null; panel.dispatchEvent(new CustomEvent("tc-drill", { detail: { filter: { all: true } } })); } }
    /** The rows as shown (drill-down, filter and sort applied), all of them, for export. */
    shownRows(p) {
      const cols = p.columns || [];
      let rows = Array.isArray(p.rows) ? p.rows : [];
      if (this.drill) rows = rows.filter(r => matches(this.drill.filter, r));
      const f = this.filter.trim().toLowerCase();
      if (f) rows = rows.filter(r => cols.some(c => String(r[c.key] ?? "").toLowerCase().includes(f)));
      if (this.sortKey) {
        const k = this.sortKey, d = this.sortDir;
        rows = [...rows].sort((a, b) => {
          const x = a[k], y = b[k];
          if (blank(x) && blank(y)) return 0; if (blank(x)) return 1; if (blank(y)) return -1;
          return (typeof x === "number" && typeof y === "number" ? x - y : String(x).localeCompare(String(y), undefined, { numeric: true })) * d;
        });
      }
      return rows;
    }
    exportRows() {
      const p = this.controller?.props; if (!p) return null;
      const cols = (p.columns || []).map(c => ({ key: c.key, label: c.label, type: c.type }));
      return { title: p.title, columns: cols, rows: this.shownRows(p).map(r => cols.map(c => c.type === "subject" || c.type === "key" ? short(r[c.key]) : r[c.key])),
        note: [this.drill ? "Showing: " + this.drill.label : "", this.filter.trim() ? `Filter: "${this.filter.trim()}"` : ""].filter(Boolean).join(" · ") };
    }
    canOpen(p, row) { return !!p.rowAction && p.rowAction.keys.every(k => !blank(row[k])); }   // a row without the keys does nothing
    sortBy(k) { if (this.sortKey === k) this.sortDir = -this.sortDir; else { this.sortKey = k; this.sortDir = 1; } }
    open(p, row) {
      const ra = p.rowAction; if (!ra || !this.canOpen(p, row)) return;
      const context = {}; for (const k of ra.keys) if (!blank(row[k])) context[k] = String(row[k]);
      if (ra.study && !context.study) context.study = ra.study;
      this.context.dispatchAction({ event: { name: ra.name, context } });
    }
    cell(c, v) {
      if (blank(v)) return html`<span class="tc-dim">–</span>`;
      switch (c.type) {
        case "number": return v;
        case "flag": return Number(v) > 0 ? html`<span class="tc-chip err">${v}</span>` : html`<span class="tc-dim">0</span>`;
        case "bool": return v === true ? "yes" : v === false ? "no" : String(v);
        case "flagbool": return v === true ? html`<span class="tc-chip err">serious</span>` : html`<span class="tc-dim">no</span>`;
        case "code": return html`<span class="tc-code">${pretty(v)}</span>`;
        case "subject": return html`<span class="tc-subj">${short(v)}</span>`;
        case "status": return html`<span class="tc-chip ${v === "overdue" ? "err" : v === "due now" || v === "open" ? "warn" : v === "resolved" ? "ok" : ""}">${v}</span>`;
        case "key": return html`<span class="tc-key" title=${v}>${short(v)}</span>`;
        case "long": return html`<span class="tc-long" title=${v}>${v}</span>`;
        default: return typeof v === "object" ? JSON.stringify(v) : String(v);
      }
    }
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      const cols = p.columns || [];
      const rows = this.shownRows(p);
      const shown = rows.slice(0, this.limit), total = Array.isArray(p.rows) ? p.rows.length : 0;
      return html`<div class="tc-table">
        <div class="tc-table-bar">${p.title ? html`<b>${p.title}</b>` : nothing}
          <input type="search" placeholder="Filter ${total} rows" aria-label="Filter rows" .value=${this.filter} @input=${e => { this.filter = e.target.value; this.limit = 25; }}>
          ${this.drill ? html`<span class="tc-drilled" role="status">Showing ${rows.length} · ${this.drill.label}
            <button type="button" aria-label="Show every row" title="Show every row" @click=${() => this.clearDrill()}>×</button></span>` : nothing}
          ${p.note ? html`<span class="tc-dim">${p.note}</span>` : nothing}</div>
        <div class="tc-scroll"><table><thead><tr>${cols.map(c => html`<th aria-sort=${this.sortKey === c.key ? (this.sortDir > 0 ? "ascending" : "descending") : "none"}>
            <button type="button" @click=${() => this.sortBy(c.key)}>${c.label}${this.sortKey === c.key ? (this.sortDir > 0 ? " ▲" : " ▼") : ""}</button></th>`)}</tr></thead>
          <tbody>${shown.map(r => html`<tr class=${this.canOpen(p, r) ? "tc-click" : ""} tabindex=${this.canOpen(p, r) ? "0" : "-1"}
              @click=${() => this.open(p, r)} @keydown=${e => { if (e.key === "Enter") this.open(p, r); }}>
              ${cols.map(c => html`<td class=${"t-" + (c.type || "text")}>${this.cell(c, r[c.key])}</td>`)}</tr>`)}
            ${shown.length ? nothing : html`<tr><td colspan=${cols.length} class="tc-dim">${total ? "No rows match." : "Nothing to show."}</td></tr>`}</tbody></table></div>
        ${rows.length > shown.length ? html`<button type="button" class="tc-more" @click=${() => this.limit += 50}>Show more (${rows.length - shown.length} left)</button>` : nothing}
      </div>`;
    }
  }

  // ---------------------------------------------------------------- SubjectTimeline
  const SubjectTimelineApi = { name: "SubjectTimeline", schema: z.object({
    subject: CommonSchemas.DynamicValue, consents: CommonSchemas.DynamicValue.optional(), visits: CommonSchemas.DynamicValue,
    adverseEvents: CommonSchemas.DynamicValue.optional(), deviations: CommonSchemas.DynamicValue.optional(),
    queries: CommonSchemas.DynamicValue.optional(), nextVisits: CommonSchemas.DynamicValue.optional(), showArm: z.boolean().optional() }) };
  class SubjectTimeline extends A2uiLitElement {
    static tagName = "tc-subject-timeline";
    api = SubjectTimelineApi;
    exportRows() {
      const p = this.controller?.props; if (!p) return null;
      const ev = this.events(p), next = Array.isArray(p.nextVisits) ? p.nextVisits : [];
      return { title: "Timeline of " + short(p.subject?.subject), columns: [{ key: "date", label: "Date" }, { key: "day", label: "Study day" }, { key: "kind", label: "Kind" },
          { key: "title", label: "Event" }, { key: "flags", label: "Flags" }, { key: "detail", label: "Detail" }, { key: "evidence", label: "Evidence" }],
        rows: [...ev.map(e => [e.date, e.day, e.kind, e.title, (e.chips || []).map(c => c[1]).join("; "), e.sub, e.evidence]),
          ...next.map(n => [n.windowOpens, "", "next visit", n.visit, n.status, `window ${n.windowOpens} to ${n.windowCloses}`, ""])] };
    }
    events(p) {
      const arr = v => Array.isArray(v) ? v : [];
      const ev = [];
      for (const c of arr(p.consents)) ev.push({ date: c.signedOn, kind: "consent", title: `Consent signed (protocol ${c.version})` });
      for (const v of arr(p.visits)) ev.push({ date: v.date, kind: v.inWindow === false ? "visit out" : "visit", title: v.visit + (v.repeat && v.repeat !== "1" ? ` #${v.repeat}` : ""),
        day: v.studyDay, chips: [
          v.inWindow === false ? ["err", `out of window (${v.windowFrom}…${v.windowTo})`] : v.inWindow === true ? ["ok", "in window"] : null,
          v.status ? ["", pretty(v.status)] : null,
          ...arr(v.missingForms).length ? [["warn", `${arr(v.missingForms).length} form${arr(v.missingForms).length > 1 ? "s" : ""} missing`]] : [],
          ...arr(v.deviations).map(d => ["err", pretty(d)])].filter(Boolean),
        sub: arr(v.missingForms).join(", "), evidence: v.evidence });
      for (const a of arr(p.adverseEvents)) ev.push({ date: a.startedOn, kind: a.serious ? "ae serious" : "ae", title: `AE: ${a.term || a.verbatim}`,
        chips: [a.serious ? ["err", "serious"] : null, a.severity ? ["", pretty(a.severity)] : null, a.grade ? ["", "grade " + a.grade] : null,
          a.outcome ? ["", pretty(a.outcome)] : null].filter(Boolean), sub: a.endedOn ? `ended ${a.endedOn}` : "ongoing", evidence: a.evidence });
      for (const d of arr(p.deviations)) ev.push({ date: d.occurredOn, kind: "dev", title: `Deviation: ${pretty(d.category)}`,
        chips: [d.class ? [d.class === "IMPORTANT" ? "err" : "", pretty(d.class)] : null, d.resolvedOn ? ["ok", "resolved"] : ["warn", "open"]].filter(Boolean),
        sub: d.text || "", evidence: d.evidence });
      for (const q of arr(p.queries)) ev.push({ date: q.openedOn, kind: "query", title: `Query on ${q.item} at ${q.visit}`,
        chips: [[q.status === "QUERY_OPEN" ? "warn" : "", pretty(q.status)], ["", `${q.daysOpen} days`]], sub: `value ${q.value}`, evidence: q.query });
      ev.sort((a, b) => String(a.date || "9999").localeCompare(String(b.date || "9999")));
      return ev;
    }
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      const s = p.subject || {}, arr = v => Array.isArray(v) ? v : [];
      const ev = this.events(p), next = arr(p.nextVisits);
      return html`<div class="tc-tl">
        <dl class="tc-tl-head">
          <div><dt>Status</dt><dd>${pretty(s.status) || "–"}</dd></div><div><dt>Site</dt><dd>${s.site || "–"}</dd></div>
          ${p.showArm ? html`<div><dt>Arm</dt><dd>${s.arm || "–"}</dd></div>` : html`<div><dt>Arm</dt><dd class="tc-dim">blinded</dd></div>`}
          <div><dt>Screened</dt><dd>${s.screenedOn || "–"}</dd></div><div><dt>Day 0</dt><dd>${s.day0 || "–"}</dd></div>
          ${s.withdrawnOn ? html`<div><dt>Withdrawn</dt><dd>${s.withdrawnOn}</dd></div>` : nothing}
          <div><dt>Visits</dt><dd>${arr(p.visits).length}</dd></div><div><dt>AEs</dt><dd>${arr(p.adverseEvents).length}</dd></div>
          <div><dt>Deviations</dt><dd>${arr(p.deviations).length}</dd></div></dl>
        <ol class="tc-tl-list">${ev.map(e => html`<li class=${e.kind}>
            <div class="tc-tl-date">${e.date || "–"}${blank(e.day) ? nothing : html`<span>day ${e.day}</span>`}</div>
            <div class="tc-tl-body"><div><b>${e.title}</b> ${(e.chips || []).map(([t, l]) => html`<span class="tc-chip ${t}">${l}</span>`)}</div>
              ${e.sub || e.evidence ? html`<div class="tc-dim">${e.sub}${e.sub && e.evidence ? " · " : ""}${e.evidence ? html`<span class="tc-key" title=${e.evidence}>${short(e.evidence)}</span>` : nothing}</div>` : nothing}</div></li>`)}
          ${next.map(n => html`<li class="next ${n.status === "overdue" ? "overdue" : ""}"><div class="tc-tl-date">${n.windowOpens}<span>to ${n.windowCloses}</span></div>
            <div class="tc-tl-body"><div><b>${n.visit}</b> <span class="tc-chip ${n.status === "overdue" ? "err" : n.status === "due now" ? "warn" : ""}">${n.status}</span>
              ${n.status === "overdue" && !n.missedVisitReported ? html`<span class="tc-chip err">no missed-visit deviation</span>` : nothing}</div></div></li>`)}
        </ol></div>`;
    }
  }

  // ---------------------------------------------------------------- Checklist (monitoring visit prep: ticks are saved by the page)
  // Ticks load and save through TCUI.hooks (the page's /api/prep), so a replayed or pinned checklist shows the saved state.
  const ChecklistApi = { name: "Checklist", schema: z.object({
    study: z.string(), site: z.string(), asOf: z.string().optional(), sections: CommonSchemas.DynamicValue, done: CommonSchemas.DynamicValue.optional(),
    itemAction: z.object({ name: z.string(), study: z.string().optional() }).optional() }) };
  class Checklist extends A2uiLitElement {
    static tagName = "tc-checklist";
    static properties = { ticks: { state: true }, hideDone: { state: true }, drill: { state: true }, err: { state: true } };
    api = ChecklistApi;
    constructor() { super(); this.ticks = null; this.hideDone = false; this.drill = null; this.err = ""; this.loaded = false; }
    connectedCallback() { super.connectedCallback(); this._off = drillable(this); }
    disconnectedCallback() { this._off?.(); super.disconnectedCallback(); }
    load(p) {
      if (this.loaded) return; this.loaded = true;
      this.ticks = { ...(p.done && typeof p.done === "object" ? p.done : {}) };
      TCUI.hooks.loadChecks?.(p.study, p.site).then(d => { if (d) this.ticks = { ...d }; }).catch(() => {});
    }
    async toggle(p, id, on) {
      const before = this.ticks;
      this.ticks = { ...this.ticks }; if (on) this.ticks[id] = { at: new Date().toISOString() }; else delete this.ticks[id];
      this.err = "";
      try { const d = await TCUI.hooks.saveCheck?.(p.study, p.site, id, on); if (d) this.ticks = { ...d }; }
      catch (e) { this.ticks = before; this.err = "Couldn't save that tick: " + e.message; }
    }
    open(p, it) {
      if (!p.itemAction || !it.subject) return;
      this.context.dispatchAction({ event: { name: p.itemAction.name, context: { subject: it.subject, study: p.itemAction.study || p.study } } });
    }
    sections(p) {
      const secs = Array.isArray(p.sections) ? p.sections : [];
      return this.drill ? secs.filter(s => matches(this.drill.filter, { section: s.id })) : secs;
    }
    exportRows() {
      const p = this.controller?.props; if (!p) return null;
      const t = this.ticks || {}, rows = [];
      for (const s of this.sections(p)) for (const it of s.items || [])
        rows.push([s.title, it.label, it.detail, short(it.subject), short(it.evidence), t[it.id] ? "yes" : "no", t[it.id]?.at ? String(t[it.id].at).slice(0, 10) : ""]);
      return { title: `Visit prep ${p.site} · ${p.study}`, columns: ["Section", "Item", "Detail", "Subject", "Evidence", "Done", "Done on"].map(l => ({ key: l.toLowerCase(), label: l })),
        rows, note: this.drill ? "Showing: " + this.drill.label : "" };
    }
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      this.load(p);
      const t = this.ticks || {}, secs = this.sections(p);
      const all = (Array.isArray(p.sections) ? p.sections : []).flatMap(s => s.items || []), done = all.filter(i => t[i.id]).length;
      return html`<div class="tc-check">
        <div class="tc-check-bar"><b>${done} of ${all.length} done</b>
          <progress max=${all.length || 1} value=${done} aria-label="Checklist progress"></progress>
          ${this.drill ? html`<span class="tc-drilled" role="status">${this.drill.label}<button type="button" aria-label="Show every section" title="Show every section"
            @click=${() => { const panel = panelOf(this); if (panel) { panel._tcDrill = null; panel.dispatchEvent(new CustomEvent("tc-drill", { detail: { filter: { all: true } } })); } }}>×</button></span>` : nothing}
          <label class="tc-dim"><input type="checkbox" .checked=${this.hideDone} @change=${e => this.hideDone = e.target.checked}> Hide done</label>
          ${p.asOf ? html`<span class="tc-dim">As of ${p.asOf}</span>` : nothing}</div>
        ${this.err ? html`<div class="error">${this.err}</div>` : nothing}
        ${secs.map(s => { const items = (s.items || []).filter(i => !(this.hideDone && t[i.id])), n = (s.items || []).filter(i => t[i.id]).length;
          return html`<section class="tc-check-sec"><h4>${s.title} <span class="tc-dim">${n}/${(s.items || []).length}</span></h4>
            ${s.hint ? html`<p class="tc-dim tc-check-hint">${s.hint}</p>` : nothing}
            ${(s.items || []).length ? nothing : html`<p class="tc-dim">Nothing open.</p>`}
            <ul>${items.map(it => html`<li class=${t[it.id] ? "done" : ""}>
              <input type="checkbox" id=${"c-" + this.uid + "-" + it.id} ?checked=${!!t[it.id]} .checked=${!!t[it.id]} @change=${e => this.toggle(p, it.id, e.target.checked)}>
              <label for=${"c-" + this.uid + "-" + it.id}><span class="tc-check-l ${it.tone || ""}">${it.label}</span>
                ${it.detail ? html`<span class="tc-dim">${it.detail}</span>` : nothing}
                ${it.evidence ? html`<span class="tc-key" title=${it.evidence}>${short(it.evidence)}</span>` : nothing}</label>
              ${it.subject && p.itemAction ? html`<button type="button" class="tc-link" @click=${() => this.open(p, it)} aria-label=${"Open subject " + short(it.subject)}>Open ${short(it.subject)}</button>` : nothing}
            </li>`)}</ul></section>`; })}
      </div>`;
    }
    get uid() { return this._uid ??= Math.random().toString(36).slice(2, 8); }
  }


  // ---------------------------------------------------------------- DeltaEditor (Amendment What-If: a drafted amendment, editable)
  // The server drafts the delta (WhatIfDraft.java) and checks it; this edits a copy and sends it with runAction. It never
  // runs anything by itself: Run what-if is the user's click, and the server checks the edited delta again.
  const DeltaEditorApi = { name: "DeltaEditor", schema: z.object({
    delta: CommonSchemas.DynamicValue, design: CommonSchemas.DynamicValue, problems: z.array(z.string()).optional(),
    canRun: z.boolean().optional(), asOf: z.string().optional(), runs: CommonSchemas.DynamicValue.optional(),
    runAction: z.object({ name: z.string(), study: z.string(), draft: z.string() }) }) };
  const RUN_GIVE_UP = 300;   // seconds before the editor stops waiting for a run's answer and lets the user try again
  const CHANGE_TYPES = [["window", "Change a window"], ["addActivity", "Add a procedure"], ["removeActivity", "Remove a procedure"],
    ["addVisit", "Add a visit"], ["removeVisit", "Remove a visit"], ["dose", "Change a dose"], ["eligibility", "Eligibility"]];
  const KEEP = { window: ["visit", "day", "before", "after"], addActivity: ["visit", "activity", "name"], removeActivity: ["visit", "activity"],
    addVisit: ["visit", "name", "day", "before", "after", "activities"], removeVisit: ["visit"], dose: ["arm", "plannedDose", "doseUnit"],
    eligibility: ["criterion", "action", "text", "category"] };
  const num = v => v === "" || v === null || v === undefined ? undefined : Number(v);
  class DeltaEditor extends A2uiLitElement {
    static tagName = "tc-delta-editor";
    static properties = { work: { state: true }, sent: { state: true }, secs: { state: true }, progress: { state: true }, failed: { state: true } };
    api = DeltaEditorApi;
    constructor() { super(); this.work = null; this.sent = false; this.secs = 0; this.progress = null; this.failed = null; this.onDone = e => this.done(e.detail); }
    connectedCallback() { super.connectedCallback(); window.addEventListener("tc-action-done", this.onDone); }
    disconnectedCallback() { super.disconnectedCallback?.(); window.removeEventListener("tc-action-done", this.onDone); this.stopTimer(); }
    stopTimer() { clearInterval(this.timer); this.timer = null; }
    // While a run is out: count the seconds and ask the server which step it is on (GET /api/whatif/progress, cheap).
    // The page that sent the action fires tc-action-done when the answer is in; on success the panel is replaced anyway.
    async tick() {
      this.secs = Math.round((Date.now() - this.started) / 1000);
      if (this.secs >= RUN_GIVE_UP) { this.stopTimer(); this.sent = false;
        this.failed = `No answer after ${RUN_GIVE_UP / 60} minutes. It may still finish: look for it under "Runs from this draft" later, or run it again.`; return; }
      try { const r = await fetch("/api/whatif/progress"); const j = r.ok ? await r.json() : null; if (this.sent && j?.running) this.progress = j.progress; } catch { /* the count still shows */ }
    }
    done(d) {
      if (!d || d.name !== "run_whatif" || !this.sent) return;
      this.stopTimer(); this.sent = false; this.progress = null;
      if (!d.ok) this.failed = d.error || "The what-if failed.";
    }
    init(p) { if (!this.work) { this.original = JSON.stringify(p.delta || {}); this.work = JSON.parse(this.original); if (!Array.isArray(this.work.changes)) this.work.changes = []; } }
    set(field, value) { this.work = { ...this.work, [field]: value }; }
    setChange(i, field, value) {
      const ch = this.work.changes.map((c, j) => j === i ? { ...c, [field]: value } : c);
      if (field === "type") ch[i] = Object.fromEntries(Object.entries(ch[i]).filter(([k]) => k === "type" || KEEP[value]?.includes(k)));
      this.work = { ...this.work, changes: ch };
    }
    addChange() { this.work = { ...this.work, changes: [...this.work.changes, { type: "window" }] }; }
    dropChange(i) { this.work = { ...this.work, changes: this.work.changes.filter((_, j) => j !== i) }; }
    reset() { this.work = JSON.parse(this.original); }
    clean() {   // what is sent: no empty fields, numbers as numbers
      const out = { ...this.work, changes: this.work.changes.map(c => Object.fromEntries(Object.entries(c)
        .filter(([, v]) => !(v === "" || v === null || v === undefined || (Array.isArray(v) && !v.length)))
        .map(([k, v]) => [k, ["day", "before", "after", "plannedDose"].includes(k) ? num(v) : v]))) };
      for (const k of ["name", "rationale"]) if (!out[k]) delete out[k];
      return out;
    }
    issues() {   // quick checks in the page; the server's checks (p.problems) cover the protocol itself
      const w = this.work, out = [];
      if (!/^\d{4}-\d{2}-\d{2}$/.test(w.effectiveFrom || "")) out.push("Give an effective date.");
      if (!String(w.newVersion || "").trim()) out.push("Give the draft a version ID.");
      if (!w.changes.length) out.push("Add at least one change.");
      w.changes.forEach((c, i) => {
        const at = `Change ${i + 1}: `;
        for (const f of ["day", "before", "after", "plannedDose"]) if (!blank(c[f]) && Number.isNaN(Number(c[f]))) out.push(at + f + " must be a number.");
        for (const f of ["before", "after"]) if (!blank(c[f]) && Number(c[f]) < 0) out.push(at + f + " can't be negative.");
        if (["window", "addActivity", "removeActivity", "removeVisit", "addVisit"].includes(c.type) && blank(c.visit)) out.push(at + "pick a visit.");
        if (c.type === "window" && blank(c.day) && blank(c.before) && blank(c.after)) out.push(at + "give a day, before or after.");
        if ((c.type === "addActivity" || c.type === "removeActivity") && blank(c.activity)) out.push(at + "pick an activity.");
        if (c.type === "addVisit" && blank(c.day)) out.push(at + "give the new visit a day.");
        if (c.type === "dose" && (blank(c.arm) || blank(c.plannedDose))) out.push(at + "pick an arm and give the dose.");
        if (c.type === "eligibility" && blank(c.criterion)) out.push(at + "name the criterion.");
      });
      return out;
    }
    run(p) {
      if (this.sent) return;
      this.sent = true; this.failed = null; this.progress = null; this.secs = 0; this.started = Date.now();
      this.stopTimer(); this.timer = setInterval(() => this.tick(), 1000);
      const a = p.runAction;
      this.context.dispatchAction({ event: { name: a.name, context: { study: a.study, draft: a.draft, delta: JSON.stringify(this.clean()) } } });
    }
    exportRows() {
      const p = this.controller?.props; if (!p || !this.work) return null;
      return { title: `Draft ${this.work.newVersion} · ${this.work.studyId}`, columns: ["Type", "Visit", "Activity", "Day", "Before", "After", "Other"].map(l => ({ key: l.toLowerCase(), label: l })),
        rows: this.work.changes.map(c => [c.type, c.visit, c.activity, c.day, c.before, c.after,
          [c.name, c.arm, TCUI.unblinded ? c.plannedDose : "", c.criterion, c.action, c.text].filter(x => !blank(x)).join(" ")]),
        note: `Effective ${this.work.effectiveFrom || "?"} · amends ${p.design?.version || "?"}` };
    }
    now(d, c) {   // what the base version has for this change's visit, in words
      const v = (d.visits || []).find(x => x.oid === c.visit);
      if (!v) return c.type === "addVisit" ? "new visit" : "";
      if (v.anchor) return "day 0 (anchor)";
      if (v.day === null || v.day === undefined) return "unscheduled";
      return `now day ${v.day}, −${v.before}/+${v.after}`;
    }
    fields(p, c, i) {
      const d = p.design || {}, visits = d.visits || [], acts = d.activities || [], arms = d.arms || [];
      const input = (f, label, type = "text", extra = {}) => html`<label class="tc-de-f">${label}
        <input type=${type} .value=${blank(c[f]) ? "" : String(c[f])} step=${type === "number" ? "1" : nothing} min=${extra.min ?? nothing}
          placeholder=${extra.ph ?? ""} size=${extra.size ?? nothing} @input=${e => this.setChange(i, f, e.target.value)}></label>`;
      const select = (f, label, opts, empty = "Pick…") => html`<label class="tc-de-f">${label}
        <select @change=${e => this.setChange(i, f, e.target.value)}>
          <option value="" ?selected=${blank(c[f])}>${empty}</option>
          ${opts.map(([v, t]) => html`<option value=${v} ?selected=${c[f] === v}>${t}</option>`)}
          ${!blank(c[f]) && !opts.some(([v]) => v === c[f]) ? html`<option value=${c[f]} selected>${c[f]} (not in protocol)</option>` : nothing}
        </select></label>`;
      const vOpts = visits.map(v => [v.oid, `${v.oid} · ${v.name || ""}`]);
      const aOpts = acts.map(a => [a.oid, `${a.oid} · ${a.name || ""}`]);
      switch (c.type) {
        case "window": return [select("visit", "Visit", vOpts.filter((_, j) => !visits[j].anchor && visits[j].day !== null && visits[j].day !== undefined)),
          input("day", "Target day", "number", { size: 5 }), input("before", "Days before", "number", { min: 0, size: 4 }), input("after", "Days after", "number", { min: 0, size: 4 })];
        case "addActivity": return [select("visit", "Visit", vOpts), select("activity", "Procedure", aOpts), input("name", "Name (new procedure)", "text", { ph: "only if new" })];
        case "removeActivity": {
          const at = visits.find(v => v.oid === c.visit)?.acts;
          return [select("visit", "Visit", vOpts), select("activity", "Procedure", Array.isArray(at) ? aOpts.filter(([o]) => at.includes(o)) : aOpts)];
        }
        case "addVisit": return [input("visit", "New visit OID", "text", { ph: "SE.W20", size: 9 }), input("name", "Name", "text", { ph: "Week 20" }),
          input("day", "Day", "number", { size: 5 }), input("before", "Days before", "number", { min: 0, size: 4 }), input("after", "Days after", "number", { min: 0, size: 4 }),
          html`<label class="tc-de-f">Procedures <select multiple size="3" @change=${e => this.setChange(i, "activities", [...e.target.selectedOptions].map(o => o.value))}>
            ${aOpts.map(([v, t]) => html`<option value=${v} ?selected=${(c.activities || []).includes(v)}>${t}</option>`)}</select></label>`];
        case "removeVisit": return [select("visit", "Visit", vOpts.filter((_, j) => !visits[j].anchor))];
        case "dose": return arms.length ? [select("arm", "Arm", arms.map(a => [a.oid, `${a.oid} · ${a.name || ""} (now ${a.plannedDose ?? "?"} ${a.doseUnit || ""})`])),
          input("plannedDose", "Planned dose", "number", { min: 0, size: 6 }), input("doseUnit", "Unit", "text", { size: 4, ph: "mg" })]
          : [html`<span class="tc-dim">Dose changes need an unblinded user.</span>`];
        case "eligibility": return [input("criterion", "Criterion", "text", { ph: "IE.INC5" }), select("action", "Action", [["add", "Add"], ["remove", "Remove"]]),
          select("category", "Kind", [["inclusion", "Inclusion"], ["exclusion", "Exclusion"]], "—"), input("text", "Text", "text", { size: 30 })];
      }
      return [];
    }
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      this.init(p);
      const w = this.work, d = p.design || {}, local = this.issues(), edited = JSON.stringify(w) !== this.original;
      const server = edited ? [] : (p.problems || []), runs = Array.isArray(p.runs) ? p.runs : [];
      const block = local.length > 0 || server.length > 0 || !p.canRun;
      return html`<div class="tc-de">
        <div class="tc-de-head">
          <label class="tc-de-f">New version <input .value=${w.newVersion || ""} size="8" @input=${e => this.set("newVersion", e.target.value)}></label>
          <label class="tc-de-f">Effective from <input type="date" .value=${w.effectiveFrom || ""} min=${d.effectiveFrom ?? nothing} @input=${e => this.set("effectiveFrom", e.target.value)}></label>
          <label class="tc-de-f tc-de-grow">Title <input .value=${w.name || ""} @input=${e => this.set("name", e.target.value)}></label>
          <span class="tc-dim">Amends ${d.version || "?"}${d.effectiveFrom ? ` (effective ${d.effectiveFrom})` : ""}${p.asOf ? ` · data as of ${p.asOf}` : ""}</span>
        </div>
        <label class="tc-de-f tc-de-why">Rationale <textarea rows="2" .value=${w.rationale || ""} placeholder="Why this change? Kept with the run." @input=${e => this.set("rationale", e.target.value)}></textarea></label>
        <ol class="tc-de-list">
          ${w.changes.map((c, i) => html`<li class="tc-de-row">
            <label class="tc-de-f">Change <select @change=${e => this.setChange(i, "type", e.target.value)}>
              ${CHANGE_TYPES.map(([v, t]) => html`<option value=${v} ?selected=${c.type === v}>${t}</option>`)}</select></label>
            ${this.fields(p, c, i)}
            <span class="tc-dim tc-de-now">${this.now(d, c)}</span>
            <button type="button" class="tc-de-x" aria-label=${`Remove change ${i + 1}`} title="Remove this change" @click=${() => this.dropChange(i)}>×</button>
          </li>`)}
        </ol>
        <div class="tc-de-bar">
          <button type="button" @click=${() => this.addChange()}>+ Add a change</button>
          ${edited ? html`<button type="button" @click=${() => this.reset()}>Undo my edits</button>` : nothing}
          <button type="button" class="primary" ?disabled=${block || this.sent} @click=${() => this.run(p)}
            title=${!p.canRun ? "Only an admin can run a what-if" : block ? "Fix the draft first" : "Replays the study with this draft in a sandbox (about 20 seconds)"}>
            ${this.sent ? html`<span class="tc-spin" aria-hidden="true"></span>Running…` : "Run what-if"}</button>
          ${this.sent ? nothing : html`<span class="tc-dim">${p.canRun ? "Runs in a sandbox: the study's data doesn't change." : "Only an admin can run it."}</span>`}
        </div>
        ${this.sent ? html`<p class="tc-de-run" role="status" aria-live="polite">
          <span><b>${this.progress ? `Step ${this.progress.step} of ${this.progress.steps}: ${this.progress.stage}` : "Starting the what-if"}</b>
          <span class="tc-dim"> · ${this.secs} s${this.secs < 45 ? " (usually about 20 s)" : ", taking longer than usual but still running"}. The study's data doesn't change.</span></span>
          ${this.progress ? html`<progress max=${this.progress.steps} .value=${this.progress.step - 0.5}></progress>` : html`<progress></progress>`}</p>` : nothing}
        ${this.failed ? html`<p class="tc-de-fail" role="alert">The what-if didn't run: ${this.failed}</p>` : nothing}
        ${local.length || server.length ? html`<ul class="tc-de-issues" role="status">${[...local, ...server.filter(s => !local.includes(s))].map(s => html`<li>${s}</li>`)}</ul>` : nothing}
        ${edited ? html`<p class="tc-dim">Edited: the server checks the draft again when you run it.</p>` : nothing}
        ${runs.length ? html`<p class="tc-dim">Runs from this draft: ${runs.map((r, i) => html`${i ? ", " : ""}<button type="button" class="tc-link"
          @click=${() => this.context.dispatchAction({ event: { name: "open_whatif", context: { study: p.runAction.study, whatif: r.whatif } } })}>${String(r.ranAt || r.whatif).slice(0, 16).replace("T", " ")}</button>`)}</p>` : nothing}
      </div>`;
    }
  }

  const impl = (api, el) => ({ ...api, tagName: el.tagName, element: el });
  const catalog = new Catalog(CATALOG_ID, "1.0", [impl(MetricCardApi, MetricCard), impl(DataTableApi, DataTable), impl(SubjectTimelineApi, SubjectTimeline),
    impl(ChecklistApi, Checklist), impl(DeltaEditorApi, DeltaEditor)]);

  // ---------------------------------------------------------------- export: CSV and print (PDF)
  // Both work from what the panel holds, which the server built for this user: a blinded user's panel never carries
  // treatment assignment. As a second guard, arm and dose columns are dropped for blinded users.
  const ARM_KEYS = new Set(["arm", "arms", "armName", "byArm", "product", "products", "treatment", "treatmentCode", "regimen", "doseAmount", "dose", "doses", "kit", "kits", "kitNumber", "lotNumber"]);
  const tables = wrap => [...wrap.querySelectorAll("tc-data-table, tc-subject-timeline, tc-checklist, tc-delta-editor")].map(el => el.exportRows?.()).filter(Boolean);
  const csvCell = v => {
    let s = v === null || v === undefined ? "" : typeof v === "object" ? JSON.stringify(v) : String(v);
    if (typeof v !== "number" && !/^-?\d+(\.\d+)?$/.test(s) && /^[=+\-@\t\r]/.test(s)) s = "'" + s;   // keep spreadsheets from running a cell as a formula
    return /[",\n\r]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s;
  };
  const slug = s => String(s || "panel").replace(/[^A-Za-z0-9]+/g, "-").replace(/^-|-$/g, "").slice(0, 60) || "panel";
  function toCsv(wrap) {
    const out = [];
    for (const t of tables(wrap)) {
      const keep = t.columns.map((c, i) => TCUI.unblinded || !ARM_KEYS.has(c.key) ? i : -1).filter(i => i >= 0);
      if (out.length) out.push("");
      if (t.note) out.push(csvCell(t.note));
      out.push(keep.map(i => csvCell(t.columns[i].label)).join(","));
      for (const r of t.rows) out.push(keep.map(i => csvCell(r[i])).join(","));
    }
    return out.length ? out.join("\r\n") + "\r\n" : null;
  }
  function exportCsv(wrap, title) {
    const csv = toCsv(wrap);
    if (!csv) { alert("This panel has no table to export."); return false; }
    const a = document.createElement("a");
    a.href = URL.createObjectURL(new Blob(["\ufeff" + csv], { type: "text/csv;charset=utf-8" }));
    a.download = `${slug(title)}-${new Date().toISOString().slice(0, 10)}.csv`;
    document.body.append(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 5000);
    return true;
  }
  /** Prints the panel alone (the browser's print dialog saves it as PDF), with every row and a report header. */
  async function printPanel(wrap, meta) {
    const els = [...wrap.querySelectorAll("tc-data-table, tc-checklist")];
    const saved = els.map(el => [el.limit, el.hideDone]);
    els.forEach(el => { if ("limit" in el) el.limit = Infinity; if ("hideDone" in el) el.hideDone = false; });
    await Promise.all(els.map(el => el.updateComplete));
    const root = document.createElement("div"); root.id = "tc-print-root";
    const head = document.createElement("header"); head.className = "tc-print-head";
    const h = document.createElement("h1"); h.textContent = meta.title || "Trial Conduct report"; head.append(h);
    const m = document.createElement("p");
    m.textContent = ["Trial Conduct", meta.study, meta.asOf ? "data as of " + meta.asOf : "", "printed " + new Date().toLocaleString(), meta.user ? "by " + meta.user : ""].filter(Boolean).join(" · ");
    head.append(m);
    if (!TCUI.unblinded) { const b = document.createElement("p"); b.className = "tc-print-blind"; b.textContent = "Blinded view: treatment assignment is not shown."; head.append(b); }
    root.append(head, wrap.cloneNode(true));
    document.body.append(root); document.body.classList.add("tc-printing");
    const done = () => { root.remove(); document.body.classList.remove("tc-printing"); els.forEach((el, i) => { if ("limit" in el) el.limit = saved[i][0]; if ("hideDone" in el) el.hideDone = saved[i][1]; }); };
    window.addEventListener("afterprint", done, { once: true });
    window.print();
    setTimeout(() => { if (root.isConnected && !window.matchMedia("print").matches) { window.removeEventListener("afterprint", done); done(); } }, 1000);
  }

  /**
   * Draws a panel ({surfaceId, title, messages, query?}) into `box`. Each panel gets its own processor, so replayed chats
   * can't collide. `onAction(action)` gets {name, context, surfaceId}. `tools` are buttons for the panel's bar:
   * [{label, title, run(wrap, button)}]. Returns a function that removes the panel.
   */
  function render(box, panel, onAction, tools) {
    const wrap = document.createElement("section");
    wrap.className = "a2ui-panel"; wrap.setAttribute("aria-label", panel.title || "Panel");
    if (tools && tools.length) {
      const bar = document.createElement("div"); bar.className = "tc-panel-bar"; bar.setAttribute("role", "toolbar"); bar.setAttribute("aria-label", (panel.title || "Panel") + " actions");
      for (const t of tools) {
        const b = document.createElement("button"); b.type = "button"; b.textContent = t.label; if (t.title) { b.title = t.title; b.setAttribute("aria-label", t.title); }
        if (t.disabled) b.disabled = true;
        b.onclick = () => t.run(wrap, b); bar.append(b);
      }
      wrap.append(bar);
    }
    box.append(wrap);
    const proc = new MessageProcessor([basicCatalog, catalog], a => onAction && onAction({ name: a.name, context: a.context || {}, surfaceId: a.surfaceId }));
    proc.onSurfaceCreated(s => { const el = document.createElement("a2ui-surface"); el.surface = s; wrap.append(el); });
    try { proc.processMessages(panel.messages); }
    catch (e) { console.error("A2UI panel", e); wrap.innerHTML = ""; const d = document.createElement("div"); d.className = "error"; d.textContent = "This panel couldn't be drawn: " + e.message; wrap.append(d); }
    return () => { try { proc.dispose(); } catch {} wrap.remove(); };
  }

  window.TCUI = { render, catalog, CATALOG_ID, exportCsv, toCsv, printPanel, unblinded: false, hooks: {} };
})();

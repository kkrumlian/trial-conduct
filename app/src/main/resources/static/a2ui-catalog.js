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

  // ---------------------------------------------------------------- MetricCard
  const MetricCardApi = { name: "MetricCard", schema: z.object({
    label: CommonSchemas.DynamicString, value: CommonSchemas.DynamicValue,
    detail: CommonSchemas.DynamicString.optional(), tone: z.enum(["neutral", "ok", "warn", "err"]).optional() }) };
  class MetricCard extends A2uiLitElement {
    static tagName = "tc-metric-card";
    api = MetricCardApi;
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      return html`<div class="tc-metric ${p.tone || "neutral"}"><div class="tc-metric-v">${p.value}</div>
        <div class="tc-metric-l">${p.label}</div>${p.detail ? html`<div class="tc-metric-d">${p.detail}</div>` : nothing}</div>`;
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
    static properties = { sortKey: { state: true }, sortDir: { state: true }, filter: { state: true }, limit: { state: true } };
    api = DataTableApi;
    constructor() { super(); this.sortKey = null; this.sortDir = 1; this.filter = ""; this.limit = 25; }
    sortBy(k) { if (this.sortKey === k) this.sortDir = -this.sortDir; else { this.sortKey = k; this.sortDir = 1; } }
    open(p, row) {
      const ra = p.rowAction; if (!ra) return;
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
        case "status": return html`<span class="tc-chip ${v === "overdue" ? "err" : v === "due now" ? "warn" : ""}">${v}</span>`;
        case "key": return html`<span class="tc-key" title=${v}>${short(v)}</span>`;
        case "long": return html`<span class="tc-long" title=${v}>${v}</span>`;
        default: return typeof v === "object" ? JSON.stringify(v) : String(v);
      }
    }
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      const cols = p.columns || [];
      let rows = Array.isArray(p.rows) ? p.rows : [];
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
      const shown = rows.slice(0, this.limit), total = Array.isArray(p.rows) ? p.rows.length : 0;
      return html`<div class="tc-table">
        <div class="tc-table-bar">${p.title ? html`<b>${p.title}</b>` : nothing}
          <input type="search" placeholder="Filter ${total} rows" aria-label="Filter rows" .value=${this.filter} @input=${e => { this.filter = e.target.value; this.limit = 25; }}>
          ${p.note ? html`<span class="tc-dim">${p.note}</span>` : nothing}</div>
        <div class="tc-scroll"><table><thead><tr>${cols.map(c => html`<th aria-sort=${this.sortKey === c.key ? (this.sortDir > 0 ? "ascending" : "descending") : "none"}>
            <button type="button" @click=${() => this.sortBy(c.key)}>${c.label}${this.sortKey === c.key ? (this.sortDir > 0 ? " ▲" : " ▼") : ""}</button></th>`)}</tr></thead>
          <tbody>${shown.map(r => html`<tr class=${p.rowAction ? "tc-click" : ""} tabindex=${p.rowAction ? "0" : "-1"}
              @click=${() => this.open(p, r)} @keydown=${e => { if (e.key === "Enter") this.open(p, r); }}>
              ${cols.map(c => html`<td class=${"t-" + (c.type || "text")}>${this.cell(c, r[c.key])}</td>`)}</tr>`)}
            ${shown.length ? nothing : html`<tr><td colspan=${cols.length} class="tc-dim">${total ? "No rows match the filter." : "Nothing to show."}</td></tr>`}</tbody></table></div>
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
    render() {
      const p = this.controller?.props; if (!p) return nothing;
      const s = p.subject || {}, arr = v => Array.isArray(v) ? v : [];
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
      const next = arr(p.nextVisits);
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

  const impl = (api, el) => ({ ...api, tagName: el.tagName, element: el });
  const catalog = new Catalog(CATALOG_ID, "1.0", [impl(MetricCardApi, MetricCard), impl(DataTableApi, DataTable), impl(SubjectTimelineApi, SubjectTimeline)]);

  /**
   * Draws a panel ({surfaceId, title, messages}) into `box`. Each panel gets its own processor, so replayed chats
   * can't collide. `onAction(action)` gets {name, context, surfaceId}. Returns a function that removes the panel.
   */
  function render(box, panel, onAction) {
    const wrap = document.createElement("section");
    wrap.className = "a2ui-panel"; wrap.setAttribute("aria-label", panel.title || "Panel");
    box.append(wrap);
    const proc = new MessageProcessor([basicCatalog, catalog], a => onAction && onAction({ name: a.name, context: a.context || {}, surfaceId: a.surfaceId }));
    proc.onSurfaceCreated(s => { const el = document.createElement("a2ui-surface"); el.surface = s; wrap.append(el); });
    try { proc.processMessages(panel.messages); }
    catch (e) { console.error("A2UI panel", e); wrap.innerHTML = ""; const d = document.createElement("div"); d.className = "error"; d.textContent = "This panel couldn't be drawn: " + e.message; wrap.append(d); }
    return () => { try { proc.dispose(); } catch {} wrap.remove(); };
  }

  window.TCUI = { render, catalog, CATALOG_ID };
})();

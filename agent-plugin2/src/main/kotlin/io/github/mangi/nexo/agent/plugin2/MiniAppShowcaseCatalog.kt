package io.github.mangi.nexo.agent.plugin2

import java.io.File

/**
 * Provides two completely independent, visually distinct built-in showcase Mini Apps
 * to prove Nexo's standalone Mini App runtime without relying on AI generation:
 * 1. `nexo.field_inspection`（「工程巡检通」）— Industrial Slate & Cobalt Navy mobile inspection & work-order terminal (supports v1 -> v2 schema upgrade)
 * 2. `nexo.data_studio`（「数析工作台」）— Crisp Alabaster & Deep Teal editorial BI analytics studio (charts, CSV import/export, AI insight)
 */
object MiniAppShowcaseCatalog {
    const val ID_FIELD_INSPECTION = "nexo.field_inspection"
    const val ID_DATA_STUDIO = "nexo.data_studio"

    data class ShowcaseMeta(
        val id: String,
        val title: String,
        val category: String,
        val summary: String,
        val accentHex: String,
    )

    val ITEMS = listOf(
        ShowcaseMeta(
            id = ID_FIELD_INSPECTION,
            title = "工程巡检通",
            category = "工程现场",
            summary = "暗色工业看板风格 · SQLite 多表工单管理、SVG 完工仪表、CSV 导出与 v1→v2 无损升级",
            accentHex = "#2563EB",
        ),
        ShowcaseMeta(
            id = ID_DATA_STUDIO,
            title = "数析工作台",
            category = "数据分析",
            summary = "清爽编辑室 BI 风格 · 动态柱状/环形 SVG 图表、表格筛选、CSV 导入导出与 AI 洞察",
            accentHex = "#0D9488",
        ),
    )

    fun writeFieldInspectionV1(dir: File): File {
        dir.mkdirs()
        writeFieldInspectionFiles(dir, version = "1.0.0", schemaVersion = 1, enableSignoff = false)
        return dir
    }

    fun writeFieldInspectionV2(dir: File): File {
        dir.mkdirs()
        writeFieldInspectionFiles(dir, version = "2.0.0", schemaVersion = 2, enableSignoff = true)
        return dir
    }

    fun writeDataStudio(dir: File): File {
        dir.mkdirs()
        writeDataStudioFiles(dir)
        return dir
    }

    private fun writeFieldInspectionFiles(
        dir: File,
        version: String,
        schemaVersion: Int,
        enableSignoff: Boolean,
    ) {
        val manifest = """
            {
              "manifestVersion": 1,
              "id": "$ID_FIELD_INSPECTION",
              "appType": "mini_app",
              "name": { "zh-CN": "工程巡检通", "default": "工程巡检通" },
              "version": "$version",
              "publisher": "nexo",
              "repository": "https://github.com/147258369zhh-lgtm/Nexo",
              "description": { "zh-CN": "现场工程项目巡检、缺陷工单闭环与报表导出终端（v$version）" },
              "license": "MIT",
              "icon": "engineering",
              "engines": { "pluginApi": "^1.0.0" },
              "miniApp": {
                "entry": "pages/index.html",
                "displayMode": "immersive",
                "themeColor": "#0B1120",
                "accentColor": "#3B82F6",
                "category": "工程现场",
                "spaFallback": true,
                "schemaVersion": $schemaVersion,
                "permissions": ["storage", "files.private", "files.export", "notify"]
              },
              "contributes": {
                "preferences": [
                  {
                    "key": "defaultSite",
                    "type": "string",
                    "title": { "zh-CN": "默认巡检标段" },
                    "description": { "zh-CN": "新建工单时自动预填的工程标段名" },
                    "default": "A区主配电房"
                  }
                ]
              }
            }
        """.trimIndent()
        File(dir, "plugin.json").writeText(manifest, Charsets.UTF_8)

        val pages = File(dir, "pages").apply { mkdirs() }
        File(pages, "index.html").writeText(
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
              <title>工程巡检通</title>
              <link rel="stylesheet" href="app.css" />
              <script src="/__nexo/nexo.js"></script>
            </head>
            <body>
              <div class="shell" data-version="$version" data-signoff="$enableSignoff">
                <header class="topbar">
                  <div>
                    <div class="eyebrow">FIELD OPS · v$version</div>
                    <h1 class="brand">工程巡检通</h1>
                  </div>
                  <div class="pill-wrap">
                    <span class="ver-badge">Schema v<span id="schemaVer">$schemaVersion</span></span>
                    <button id="btnExport" class="action-chip">导出 CSV</button>
                  </div>
                </header>

                <main id="viewOverview" class="view active">
                  <section class="hero-card">
                    <div class="gauge-box">
                      <svg viewBox="0 0 120 120" class="gauge">
                        <circle cx="60" cy="60" r="50" class="track"></circle>
                        <circle cx="60" cy="60" r="50" class="progress" id="gaugeRing"
                          stroke-dasharray="314" stroke-dashoffset="314"></circle>
                      </svg>
                      <div class="gauge-center">
                        <div class="gauge-pct" id="rateText">0%</div>
                        <div class="gauge-sub">闭环率</div>
                      </div>
                    </div>
                    <div class="hero-stats">
                      <div class="stat-item"><span>总工单</span><strong id="statTotal">0</strong></div>
                      <div class="stat-item"><span>待整改</span><strong id="statOpen" class="warn">0</strong></div>
                      <div class="stat-item"><span>高风险</span><strong id="statHigh" class="crit">0</strong></div>
                      <div class="stat-item"><span>已验收</span><strong id="statDone" class="ok">0</strong></div>
                    </div>
                  </section>

                  <section class="panel">
                    <div class="panel-head">
                      <h2>活跃巡检项目</h2>
                      <span class="muted" id="originHint">独立 SQLite 沙箱存储</span>
                    </div>
                    <div id="projectList" class="project-list"></div>
                  </section>
                </main>

                <main id="viewOrders" class="view">
                  <div class="filter-bar" id="filterBar">
                    <button class="flt active" data-filter="all">全部</button>
                    <button class="flt" data-filter="open">待处理</button>
                    <button class="flt" data-filter="doing">整改中</button>
                    <button class="flt" data-filter="done">已闭环</button>
                  </div>
                  <div id="orderList" class="order-list"></div>
                </main>

                <main id="viewCreate" class="view">
                  <section class="panel form-panel">
                    <h2>登记现场巡检工单</h2>
                    <label>所属工程区段
                      <input id="inSite" type="text" placeholder="如：A区主配电房 #2 柜" />
                    </label>
                    <label>隐患或巡检描述
                      <textarea id="inTitle" rows="3" placeholder="输入设备温升、渗水、接地或安全隐患详情…"></textarea>
                    </label>
                    <label>风险等级
                      <select id="inSeverity">
                        <option value="low">一般观察</option>
                        <option value="medium" selected>中等隐患</option>
                        <option value="high">高危紧急</option>
                      </select>
                    </label>
                    ${if (enableSignoff) """
                    <label>v2 验收签字人（可选）
                      <input id="inSignoff" type="text" placeholder="工区工程师姓名" />
                    </label>
                    """.trimIndent() else ""}
                    <button id="btnSubmit" class="primary-btn">写入独立工单库</button>
                  </section>
                </main>

                <nav class="tabbar">
                  <button class="tab active" data-tab="Overview">巡检总览</button>
                  <button class="tab" data-tab="Orders">工单台账</button>
                  <button class="tab" data-tab="Create">新建上报</button>
                </nav>
              </div>
              <script src="app.js"></script>
            </body>
            </html>
            """.trimIndent(),
            Charsets.UTF_8,
        )

        File(pages, "app.css").writeText(
            """
            * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
            body {
              margin: 0;
              background: #0B1120;
              color: #E2E8F0;
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
              font-size: 14px;
            }
            .shell {
              min-height: 100vh;
              padding: 52px 16px 86px;
              max-width: 720px;
              margin: 0 auto;
            }
            .topbar {
              display: flex;
              justify-content: space-between;
              align-items: flex-end;
              margin-bottom: 18px;
              gap: 12px;
            }
            .eyebrow {
              font-size: 10px;
              letter-spacing: 1.4px;
              color: #60A5FA;
              font-weight: 700;
            }
            .brand { margin: 2px 0 0; font-size: 24px; font-weight: 700; color: #F8FAFC; }
            .pill-wrap { display: flex; gap: 8px; align-items: center; }
            .ver-badge {
              padding: 5px 10px;
              border-radius: 999px;
              background: #1E293B;
              border: 1px solid #334155;
              font-size: 11px;
              color: #93C5FD;
            }
            .action-chip {
              border: none;
              padding: 7px 12px;
              border-radius: 999px;
              background: #2563EB;
              color: #FFFFFF;
              font-weight: 600;
              font-size: 12px;
            }
            .view { display: none; }
            .view.active { display: block; }
            .hero-card {
              display: flex;
              align-items: center;
              gap: 18px;
              padding: 18px;
              border-radius: 20px;
              background: linear-gradient(135deg, #172554 0%, #0F172A 100%);
              border: 1px solid rgba(59, 130, 246, 0.28);
              margin-bottom: 16px;
            }
            .gauge-box { position: relative; width: 108px; height: 108px; flex-shrink: 0; }
            .gauge { width: 108px; height: 108px; transform: rotate(-90deg); }
            .track { fill: none; stroke: rgba(148, 163, 184, 0.18); stroke-width: 10; }
            .progress {
              fill: none; stroke: #3B82F6; stroke-width: 10;
              stroke-linecap: round; transition: stroke-dashoffset 0.35s ease;
            }
            .gauge-center {
              position: absolute; inset: 0; display: flex; flex-direction: column;
              align-items: center; justify-content: center;
            }
            .gauge-pct { font-size: 21px; font-weight: 800; color: #FFFFFF; }
            .gauge-sub { font-size: 11px; color: #94A3B8; }
            .hero-stats {
              flex: 1; display: grid; grid-template-columns: repeat(2, 1fr); gap: 10px;
            }
            .stat-item {
              background: rgba(15, 23, 42, 0.6); padding: 10px 12px; border-radius: 14px;
              border: 1px solid rgba(148, 163, 184, 0.14);
            }
            .stat-item span { display: block; font-size: 11px; color: #94A3B8; }
            .stat-item strong { font-size: 18px; color: #F8FAFC; }
            .stat-item strong.warn { color: #FBBF24; }
            .stat-item strong.crit { color: #F87171; }
            .stat-item strong.ok { color: #34D399; }
            .panel {
              background: #111827;
              border: 1px solid #1F2937;
              border-radius: 18px;
              padding: 16px;
              margin-bottom: 14px;
            }
            .panel-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
            .panel h2 { margin: 0; font-size: 16px; color: #F1F5F9; }
            .muted { font-size: 11px; color: #64748B; }
            .project-item {
              display: flex; justify-content: space-between; align-items: center;
              padding: 12px; border-radius: 12px; background: #1E293B; margin-bottom: 8px;
            }
            .project-item:last-child { margin-bottom: 0; }
            .project-title { font-weight: 600; color: #F8FAFC; }
            .project-sub { font-size: 12px; color: #94A3B8; margin-top: 2px; }
            .filter-bar { display: flex; gap: 8px; margin-bottom: 12px; flex-wrap: wrap; }
            .flt {
              border: 1px solid #334155; background: #111827; color: #CBD5E1;
              padding: 6px 14px; border-radius: 999px; font-size: 12px;
            }
            .flt.active { background: #2563EB; border-color: #2563EB; color: #FFFFFF; font-weight: 600; }
            .order-card {
              background: #111827; border: 1px solid #1F2937; border-radius: 16px;
              padding: 14px; margin-bottom: 10px;
            }
            .order-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
            .sev {
              font-size: 11px; padding: 3px 8px; border-radius: 999px; font-weight: 600;
            }
            .sev.high { background: rgba(239, 68, 68, 0.16); color: #FCA5A5; }
            .sev.medium { background: rgba(245, 158, 11, 0.16); color: #FCD34D; }
            .sev.low { background: rgba(59, 130, 246, 0.16); color: #93C5FD; }
            .order-title { font-size: 15px; font-weight: 600; margin: 8px 0 4px; color: #F8FAFC; }
            .order-meta { font-size: 12px; color: #94A3B8; }
            .order-actions { display: flex; gap: 8px; margin-top: 10px; }
            .mini-btn {
              border: 1px solid #334155; background: #1E293B; color: #E2E8F0;
              padding: 6px 12px; border-radius: 10px; font-size: 12px;
            }
            .mini-btn.danger { color: #FCA5A5; border-color: rgba(239, 68, 68, 0.35); }
            .form-panel label { display: block; margin-top: 12px; font-size: 12px; color: #94A3B8; }
            .form-panel input, .form-panel textarea, .form-panel select {
              width: 100%; margin-top: 6px; padding: 11px 12px; border-radius: 12px;
              border: 1px solid #334155; background: #0F172A; color: #F8FAFC; font-size: 14px;
            }
            .primary-btn {
              width: 100%; margin-top: 16px; border: none; border-radius: 14px;
              padding: 13px; background: #2563EB; color: #FFFFFF; font-size: 15px; font-weight: 600;
            }
            .tabbar {
              position: fixed; left: 16px; right: 16px; bottom: 14px; max-width: 688px; margin: 0 auto;
              display: grid; grid-template-columns: repeat(3, 1fr); gap: 6px; padding: 6px;
              background: rgba(15, 23, 42, 0.92); backdrop-filter: blur(12px);
              border: 1px solid #1E293B; border-radius: 18px;
            }
            .tab {
              border: none; background: transparent; color: #94A3B8;
              padding: 10px 6px; border-radius: 12px; font-size: 13px; font-weight: 600;
            }
            .tab.active { background: #2563EB; color: #FFFFFF; }
            """.trimIndent(),
            Charsets.UTF_8,
        )

        File(pages, "app.js").writeText(
            """
            (function () {
              var activeFilter = 'all';
              var shell = document.querySelector('.shell');
              var enableSignoff = shell && shell.dataset.signoff === 'true';

              async function initDb() {
                await nexo.db.migrate(1, [
                  'CREATE TABLE IF NOT EXISTS projects (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, zone TEXT NOT NULL, lead TEXT NOT NULL)',
                  'CREATE TABLE IF NOT EXISTS work_orders (id INTEGER PRIMARY KEY AUTOINCREMENT, site TEXT NOT NULL, title TEXT NOT NULL, severity TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL)'
                ]);
                if (enableSignoff) {
                  await nexo.db.migrate(2, [
                    "ALTER TABLE work_orders ADD COLUMN signoff TEXT NOT NULL DEFAULT ''"
                  ]);
                }
                var ver = await nexo.db.schemaVersion();
                document.getElementById('schemaVer').textContent = String(ver);
                var existing = await nexo.db.query('SELECT COUNT(*) AS cnt FROM projects');
                if (!existing.length || Number(existing[0].cnt) === 0) {
                  await nexo.db.transaction([
                    { sql: 'INSERT INTO projects (name, zone, lead) VALUES (?, ?, ?)', args: ['一期主配电变电站', '东区 B2 层', '张工'] },
                    { sql: 'INSERT INTO projects (name, zone, lead) VALUES (?, ?, ?)', args: ['冷却塔循环管廊', '动力中心 3F', '林工'] }
                  ]);
                }
                var ordersCount = await nexo.db.query('SELECT COUNT(*) AS cnt FROM work_orders');
                if (!ordersCount.length || Number(ordersCount[0].cnt) === 0) {
                  var now = Date.now();
                  await nexo.db.transaction([
                    { sql: 'INSERT INTO work_orders (site, title, severity, status, created_at) VALUES (?, ?, ?, ?, ?)', args: ['A区主配电房 #2 柜', '红外测温偏高 11°C，需复核铜排螺栓力矩', 'high', 'open', now - 7200000] },
                    { sql: 'INSERT INTO work_orders (site, title, severity, status, created_at) VALUES (?, ?, ?, ?, ?)', args: ['动力中心 3F 泵房', '2号止回阀法兰微渗，已安排停机垫片更换', 'medium', 'doing', now - 3600000] },
                    { sql: 'INSERT INTO work_orders (site, title, severity, status, created_at) VALUES (?, ?, ?, ?, ?)', args: ['西侧地下消防通道', '应急照明蓄电池自检完毕，照度达标', 'low', 'done', now - 1800000] }
                  ]);
                }
                var defaultSite = await nexo.preferences.get('defaultSite');
                if (defaultSite) {
                  document.getElementById('inSite').value = defaultSite;
                }
                var info = await nexo.app.info();
                document.getElementById('originHint').textContent = 'SQLite v' + info.schemaVersion + ' · ' + ((info.dbBytes / 1024).toFixed(1)) + ' KB';
              }

              async function refreshAll() {
                var projects = await nexo.db.query('SELECT * FROM projects ORDER BY id ASC');
                var orders = await nexo.db.query('SELECT * FROM work_orders ORDER BY id DESC');

                var total = orders.length;
                var done = orders.filter(function (o) { return o.status === 'done'; }).length;
                var open = orders.filter(function (o) { return o.status !== 'done'; }).length;
                var high = orders.filter(function (o) { return o.severity === 'high' && o.status !== 'done'; }).length;
                var rate = total ? Math.round((done / total) * 100) : 0;

                document.getElementById('statTotal').textContent = total;
                document.getElementById('statOpen').textContent = open;
                document.getElementById('statHigh').textContent = high;
                document.getElementById('statDone').textContent = done;
                document.getElementById('rateText').textContent = rate + '%';
                document.getElementById('gaugeRing').style.strokeDashoffset = String(314 - (314 * rate) / 100);

                document.getElementById('projectList').innerHTML = projects.map(function (p) {
                  return '<div class="project-item"><div><div class="project-title">' + escapeHtml(p.name) + '</div>' +
                    '<div class="project-sub">' + escapeHtml(p.zone) + ' · 负责人：' + escapeHtml(p.lead) + '</div></div>' +
                    '<span class="sev low">正常在管</span></div>';
                }).join('');

                var filtered = orders.filter(function (o) { return activeFilter === 'all' || o.status === activeFilter; });
                document.getElementById('orderList').innerHTML = filtered.length ? filtered.map(function (o) {
                  var sevText = o.severity === 'high' ? '高危' : (o.severity === 'medium' ? '中等' : '一般');
                  var statusText = o.status === 'done' ? '已闭环' : (o.status === 'doing' ? '整改中' : '待处理');
                  var nextStatus = o.status === 'open' ? 'doing' : (o.status === 'doing' ? 'done' : 'open');
                  var nextLabel = o.status === 'open' ? '开始整改' : (o.status === 'doing' ? '标记闭环' : '重新开启');
                  var signoffLine = (enableSignoff && o.signoff) ? (' · 验收人：' + escapeHtml(o.signoff)) : '';
                  return '<div class="order-card">' +
                    '<div class="order-top"><span class="muted">' + escapeHtml(o.site) + '</span>' +
                    '<span class="sev ' + escapeHtml(o.severity) + '">' + sevText + ' · ' + statusText + '</span></div>' +
                    '<div class="order-title">' + escapeHtml(o.title) + '</div>' +
                    '<div class="order-meta">单号 #' + o.id + signoffLine + '</div>' +
                    '<div class="order-actions">' +
                    '<button class="mini-btn" data-advance="' + o.id + '" data-next="' + nextStatus + '">' + nextLabel + '</button>' +
                    '<button class="mini-btn danger" data-del="' + o.id + '">删除</button>' +
                    '</div></div>';
                }).join('') : '<div class="panel"><span class="muted">当前筛选条件下暂无工单</span></div>';
              }

              function escapeHtml(s) {
                return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
                  return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c];
                });
              }

              document.querySelectorAll('.tab').forEach(function (btn) {
                btn.addEventListener('click', function () {
                  document.querySelectorAll('.tab').forEach(function (b) { b.classList.remove('active'); });
                  document.querySelectorAll('.view').forEach(function (v) { v.classList.remove('active'); });
                  btn.classList.add('active');
                  document.getElementById('view' + btn.dataset.tab).classList.add('active');
                });
              });

              document.getElementById('filterBar').addEventListener('click', function (ev) {
                var target = ev.target.closest('.flt');
                if (!target) return;
                activeFilter = target.dataset.filter;
                document.querySelectorAll('.flt').forEach(function (b) { b.classList.remove('active'); });
                target.classList.add('active');
                refreshAll();
              });

              document.getElementById('orderList').addEventListener('click', async function (ev) {
                var adv = ev.target.closest('[data-advance]');
                if (adv) {
                  await nexo.db.execute('UPDATE work_orders SET status = ? WHERE id = ?', [adv.dataset.next, Number(adv.dataset.advance)]);
                  await refreshAll();
                  return;
                }
                var del = ev.target.closest('[data-del]');
                if (del) {
                  await nexo.db.execute('DELETE FROM work_orders WHERE id = ?', [Number(del.dataset.del)]);
                  await nexo.ui.toast('工单已移除');
                  await refreshAll();
                }
              });

              document.getElementById('btnSubmit').addEventListener('click', async function () {
                var site = document.getElementById('inSite').value.trim() || '现场标段';
                var title = document.getElementById('inTitle').value.trim();
                var severity = document.getElementById('inSeverity').value;
                var signoffEl = document.getElementById('inSignoff');
                var signoff = signoffEl ? signoffEl.value.trim() : '';
                if (!title) {
                  await nexo.ui.toast('请填写隐患或巡检描述');
                  return;
                }
                if (enableSignoff) {
                  await nexo.db.execute(
                    'INSERT INTO work_orders (site, title, severity, status, created_at, signoff) VALUES (?, ?, ?, ?, ?, ?)',
                    [site, title, severity, 'open', Date.now(), signoff]
                  );
                } else {
                  await nexo.db.execute(
                    'INSERT INTO work_orders (site, title, severity, status, created_at) VALUES (?, ?, ?, ?, ?)',
                    [site, title, severity, 'open', Date.now()]
                  );
                }
                document.getElementById('inTitle').value = '';
                if (signoffEl) signoffEl.value = '';
                await nexo.ui.toast('工单已保存至本地 SQLite');
                await refreshAll();
                document.querySelector('.tab[data-tab="Orders"]').click();
              });

              document.getElementById('btnExport').addEventListener('click', async function () {
                try {
                  var rows = await nexo.db.query('SELECT id, site, title, severity, status FROM work_orders ORDER BY id ASC');
                  var csv = 'ID,区段,描述,风险,状态\n' + rows.map(function (r) {
                    return [r.id, r.site, r.title, r.severity, r.status].map(function (cell) {
                      return '"' + String(cell == null ? '' : cell).replace(/"/g, '""') + '"';
                    }).join(',');
                  }).join('\n');
                  var res = await nexo.files.exportFile({ filename: 'field-inspection-orders.csv', content: csv });
                  if (res && res.exported) await nexo.ui.toast('已导出 ' + rows.length + ' 条工单');
                } catch (err) {
                  await nexo.ui.toast(err.message || '请先在右上角菜单授权导出文件权限');
                }
              });

              initDb().then(refreshAll).catch(function (err) {
                nexo.ui.toast('初始化失败：' + (err.message || err));
              });
            })();
            """.trimIndent(),
            Charsets.UTF_8,
        )
    }

    private fun writeDataStudioFiles(dir: File) {
        val manifest = """
            {
              "manifestVersion": 1,
              "id": "$ID_DATA_STUDIO",
              "appType": "mini_app",
              "name": { "zh-CN": "数析工作台", "default": "数析工作台" },
              "version": "1.0.0",
              "publisher": "nexo",
              "repository": "https://github.com/147258369zhh-lgtm/Nexo",
              "description": { "zh-CN": "轻量个人 BI 数据表、实时 SVG 柱状/分布图表、CSV 导入导出与 AI 洞察分析" },
              "license": "MIT",
              "icon": "analytics",
              "engines": { "pluginApi": "^1.0.0" },
              "miniApp": {
                "entry": "pages/index.html",
                "displayMode": "immersive",
                "themeColor": "#F8FAFC",
                "accentColor": "#0D9488",
                "category": "数据分析",
                "spaFallback": true,
                "schemaVersion": 1,
                "permissions": ["storage", "files.private", "files.export", "files.import", "models.generate", "notify"]
              },
              "contributes": {}
            }
        """.trimIndent()
        File(dir, "plugin.json").writeText(manifest, Charsets.UTF_8)

        val pages = File(dir, "pages").apply { mkdirs() }
        File(pages, "index.html").writeText(
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
              <title>数析工作台</title>
              <link rel="stylesheet" href="studio.css" />
              <script src="/__nexo/nexo.js"></script>
            </head>
            <body>
              <div class="studio">
                <header class="header">
                  <div>
                    <div class="kicker">NEXO ANALYTICS STUDIO</div>
                    <h1>数析工作台</h1>
                  </div>
                  <div class="header-actions">
                    <button id="btnImport" class="ghost-btn">导入 CSV</button>
                    <button id="btnExport" class="teal-btn">导出</button>
                  </div>
                </header>

                <section class="kpi-row">
                  <div class="kpi-card">
                    <div class="kpi-label">样本总额</div>
                    <div class="kpi-val" id="kpiSum">0</div>
                  </div>
                  <div class="kpi-card">
                    <div class="kpi-label">均值指标</div>
                    <div class="kpi-val" id="kpiAvg">0</div>
                  </div>
                  <div class="kpi-card">
                    <div class="kpi-label">峰值条目</div>
                    <div class="kpi-val" id="kpiTop">-</div>
                  </div>
                </section>

                <section class="chips" id="catChips"></section>

                <section class="card">
                  <div class="card-title-row">
                    <h2>维度对比图 (实时 SVG)</h2>
                    <span class="badge" id="rowCountBadge">0 条</span>
                  </div>
                  <svg id="barChart" viewBox="0 0 360 170" class="chart-svg"></svg>
                </section>

                <section class="card ai-card">
                  <div class="card-title-row">
                    <h2>AI 智能洞察</h2>
                    <button id="btnAiInsight" class="ai-btn">生成洞察</button>
                  </div>
                  <div id="aiOutput" class="ai-output">点击「生成洞察」，通过 Capability Broker 安全调用你已配置的 Nexo 模型解读当前数据分布。</div>
                </section>

                <section class="card">
                  <div class="card-title-row">
                    <h2>数据明细</h2>
                    <button id="btnToggleAdd" class="ghost-btn">+ 新增指标</button>
                  </div>
                  <div id="addForm" class="add-form hidden">
                    <input id="inLabel" type="text" placeholder="指标名称，如：华东转化" />
                    <input id="inCategory" type="text" placeholder="分组，如：渠道 / 产品 / 成本" />
                    <input id="inValue" type="number" placeholder="数值，如：128" />
                    <button id="btnAddRow" class="teal-btn full">添加到独立数据集</button>
                  </div>
                  <div id="tableBody" class="table-list"></div>
                </section>
              </div>
              <script src="studio.js"></script>
            </body>
            </html>
            """.trimIndent(),
            Charsets.UTF_8,
        )

        File(pages, "studio.css").writeText(
            """
            * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
            body {
              margin: 0;
              background: #F8FAFC;
              color: #0F172A;
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
              font-size: 14px;
            }
            .studio {
              max-width: 740px;
              margin: 0 auto;
              padding: 50px 16px 36px;
            }
            .header {
              display: flex; justify-content: space-between; align-items: flex-end;
              margin-bottom: 16px; gap: 10px;
            }
            .kicker { font-size: 10px; letter-spacing: 1.5px; color: #0D9488; font-weight: 700; }
            h1 { margin: 2px 0 0; font-size: 25px; font-weight: 750; letter-spacing: -0.4px; }
            .header-actions { display: flex; gap: 8px; }
            .ghost-btn {
              border: 1px solid #CBD5E1; background: #FFFFFF; color: #334155;
              padding: 7px 12px; border-radius: 12px; font-size: 12px; font-weight: 600;
            }
            .teal-btn {
              border: none; background: #0D9488; color: #FFFFFF;
              padding: 8px 14px; border-radius: 12px; font-size: 12px; font-weight: 600;
            }
            .teal-btn.full { width: 100%; padding: 11px; margin-top: 4px; }
            .kpi-row {
              display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; margin-bottom: 14px;
            }
            .kpi-card {
              background: #FFFFFF; border: 1px solid #E2E8F0; border-radius: 16px;
              padding: 12px; box-shadow: 0 2px 8px rgba(15, 23, 42, 0.03);
            }
            .kpi-label { font-size: 11px; color: #64748B; }
            .kpi-val { font-size: 20px; font-weight: 750; color: #0F172A; margin-top: 4px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
            .chips { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
            .chip {
              border: 1px solid #CBD5E1; background: #FFFFFF; color: #475569;
              padding: 6px 12px; border-radius: 999px; font-size: 12px;
            }
            .chip.active { background: #0F172A; border-color: #0F172A; color: #FFFFFF; font-weight: 600; }
            .card {
              background: #FFFFFF; border: 1px solid #E2E8F0; border-radius: 20px;
              padding: 16px; margin-bottom: 14px; box-shadow: 0 4px 16px rgba(15, 23, 42, 0.03);
            }
            .card-title-row { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; }
            .card h2 { margin: 0; font-size: 15px; font-weight: 700; color: #1E293B; }
            .badge {
              font-size: 11px; padding: 3px 9px; border-radius: 999px;
              background: #CCFBF1; color: #0F766E; font-weight: 600;
            }
            .chart-svg { width: 100%; height: auto; display: block; }
            .ai-card {
              background: linear-gradient(135deg, #F0FDFA 0%, #FFFFFF 100%);
              border-color: #99F6E4;
            }
            .ai-btn {
              border: none; background: #0F766E; color: #FFFFFF;
              padding: 6px 12px; border-radius: 999px; font-size: 12px; font-weight: 600;
            }
            .ai-output {
              font-size: 13px; line-height: 1.55; color: #1E293B; white-space: pre-wrap;
            }
            .add-form { display: grid; gap: 8px; margin-bottom: 12px; padding: 12px; background: #F8FAFC; border-radius: 14px; }
            .add-form.hidden { display: none; }
            .add-form input {
              width: 100%; padding: 9px 11px; border-radius: 10px;
              border: 1px solid #CBD5E1; background: #FFFFFF; font-size: 13px;
            }
            .table-row {
              display: flex; justify-content: space-between; align-items: center;
              padding: 10px 0; border-bottom: 1px solid #F1F5F9;
            }
            .table-row:last-child { border-bottom: none; }
            .row-name { font-weight: 600; color: #0F172A; }
            .row-cat { font-size: 11px; color: #64748B; }
            .row-right { display: flex; align-items: center; gap: 10px; }
            .row-val { font-weight: 700; color: #0D9488; font-size: 15px; }
            .del-x { border: none; background: #FEE2E2; color: #DC2626; width: 24px; height: 24px; border-radius: 999px; font-weight: 700; }
            """.trimIndent(),
            Charsets.UTF_8,
        )

        File(pages, "studio.js").writeText(
            """
            (function () {
              var activeCat = '全部';

              async function init() {
                await nexo.db.migrate(1, [
                  'CREATE TABLE IF NOT EXISTS metrics (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT NOT NULL, category TEXT NOT NULL, val REAL NOT NULL)'
                ]);
                var cnt = await nexo.db.query('SELECT COUNT(*) AS c FROM metrics');
                if (!cnt.length || Number(cnt[0].c) === 0) {
                  await nexo.db.transaction([
                    { sql: 'INSERT INTO metrics (label, category, val) VALUES (?, ?, ?)', args: ['自然搜索', '获客渠道', 420] },
                    { sql: 'INSERT INTO metrics (label, category, val) VALUES (?, ?, ?)', args: ['社区口碑', '获客渠道', 310] },
                    { sql: 'INSERT INTO metrics (label, category, val) VALUES (?, ?, ?)', args: ['插件市场', '产品触达', 275] },
                    { sql: 'INSERT INTO metrics (label, category, val) VALUES (?, ?, ?)', args: ['自动化流', '产品触达', 190] },
                    { sql: 'INSERT INTO metrics (label, category, val) VALUES (?, ?, ?)', args: ['算力推理', '运行效能', 145] }
                  ]);
                }
                var savedCat = await nexo.storage.get('active_category');
                if (savedCat) activeCat = savedCat;
              }

              function escapeHtml(s) {
                return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
                  return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c];
                });
              }

              async function render() {
                var all = await nexo.db.query('SELECT * FROM metrics ORDER BY val DESC, id ASC');
                var categories = ['全部'];
                all.forEach(function (r) {
                  if (categories.indexOf(r.category) === -1) categories.push(r.category);
                });
                if (categories.indexOf(activeCat) === -1) activeCat = '全部';

                document.getElementById('catChips').innerHTML = categories.map(function (c) {
                  return '<button class="chip ' + (c === activeCat ? 'active' : '') + '" data-cat="' + escapeHtml(c) + '">' + escapeHtml(c) + '</button>';
                }).join('');

                var rows = activeCat === '全部' ? all : all.filter(function (r) { return r.category === activeCat; });
                var sum = rows.reduce(function (acc, r) { return acc + Number(r.val || 0); }, 0);
                var avg = rows.length ? (sum / rows.length).toFixed(1) : '0';
                var top = rows.length ? rows[0].label : '-';

                document.getElementById('kpiSum').textContent = sum.toFixed(0);
                document.getElementById('kpiAvg').textContent = avg;
                document.getElementById('kpiTop').textContent = top;
                document.getElementById('rowCountBadge').textContent = rows.length + ' 项';

                renderSvgChart(rows.slice(0, 6));

                document.getElementById('tableBody').innerHTML = rows.map(function (r) {
                  return '<div class="table-row"><div><div class="row-name">' + escapeHtml(r.label) + '</div>' +
                    '<div class="row-cat">' + escapeHtml(r.category) + '</div></div>' +
                    '<div class="row-right"><span class="row-val">' + Number(r.val) + '</span>' +
                    '<button class="del-x" data-id="' + r.id + '">×</button></div></div>';
                }).join('');
              }

              function renderSvgChart(items) {
                var svg = document.getElementById('barChart');
                if (!items.length) {
                  svg.innerHTML = '<text x="180" y="90" text-anchor="middle" fill="#94A3B8" font-size="13">暂无可绘制数据</text>';
                  return;
                }
                var maxVal = Math.max.apply(null, items.map(function (i) { return Math.max(1, Number(i.val)); }));
                var w = 360;
                var h = 170;
                var padX = 20;
                var chartW = w - padX * 2;
                var slotW = chartW / items.length;
                var barW = Math.min(34, slotW * 0.56);
                var html = '<line x1="16" y1="138" x2="344" y2="138" stroke="#E2E8F0" stroke-width="1" />';
                items.forEach(function (item, idx) {
                  var val = Number(item.val || 0);
                  var barH = Math.max(8, (val / maxVal) * 102);
                  var x = padX + idx * slotW + (slotW - barW) / 2;
                  var y = 138 - barH;
                  var cx = x + barW / 2;
                  var color = idx === 0 ? '#0D9488' : '#14B8A6';
                  html += '<rect x="' + x.toFixed(1) + '" y="' + y.toFixed(1) + '" width="' + barW.toFixed(1) + '" height="' + barH.toFixed(1) + '" rx="6" fill="' + color + '" />';
                  html += '<text x="' + cx.toFixed(1) + '" y="' + (y - 6).toFixed(1) + '" text-anchor="middle" fill="#0F172A" font-size="10" font-weight="700">' + val + '</text>';
                  html += '<text x="' + cx.toFixed(1) + '" y="154" text-anchor="middle" fill="#64748B" font-size="10">' + escapeHtml(String(item.label).slice(0, 5)) + '</text>';
                });
                svg.innerHTML = html;
              }

              document.getElementById('catChips').addEventListener('click', async function (ev) {
                var btn = ev.target.closest('[data-cat]');
                if (!btn) return;
                activeCat = btn.dataset.cat;
                await nexo.storage.set('active_category', activeCat);
                await render();
              });

              document.getElementById('btnToggleAdd').addEventListener('click', function () {
                document.getElementById('addForm').classList.toggle('hidden');
              });

              document.getElementById('btnAddRow').addEventListener('click', async function () {
                var label = document.getElementById('inLabel').value.trim();
                var category = document.getElementById('inCategory').value.trim() || '自定义';
                var val = Number(document.getElementById('inValue').value);
                if (!label || isNaN(val)) {
                  await nexo.ui.toast('请输入有效指标名称与数值');
                  return;
                }
                await nexo.db.execute('INSERT INTO metrics (label, category, val) VALUES (?, ?, ?)', [label, category, val]);
                document.getElementById('inLabel').value = '';
                document.getElementById('inValue').value = '';
                document.getElementById('addForm').classList.add('hidden');
                await render();
              });

              document.getElementById('tableBody').addEventListener('click', async function (ev) {
                var del = ev.target.closest('[data-id]');
                if (!del) return;
                await nexo.db.execute('DELETE FROM metrics WHERE id = ?', [Number(del.dataset.id)]);
                await render();
              });

              document.getElementById('btnExport').addEventListener('click', async function () {
                try {
                  var rows = await nexo.db.query('SELECT label, category, val FROM metrics ORDER BY val DESC');
                  var csv = '指标,分组,数值\n' + rows.map(function (r) { return r.label + ',' + r.category + ',' + r.val; }).join('\n');
                  await nexo.files.exportFile({ filename: 'data-studio-metrics.csv', content: csv });
                } catch (err) {
                  await nexo.ui.toast(err.message || '请先在右上角菜单开启「导出文件」权限');
                }
              });

              document.getElementById('btnImport').addEventListener('click', async function () {
                try {
                  var res = await nexo.files.importFile({ mimeTypes: ['text/csv', 'text/plain', '*/*'] });
                  if (!res || !res.imported || !res.content) return;
                  var lines = String(res.content).split(/\r?\n/).filter(Boolean).slice(1);
                  var stmts = [];
                  lines.forEach(function (line) {
                    var cols = line.split(',');
                    if (cols.length >= 3 && !isNaN(Number(cols[2]))) {
                      stmts.push({
                        sql: 'INSERT INTO metrics (label, category, val) VALUES (?, ?, ?)',
                        args: [cols[0].trim(), cols[1].trim() || '导入', Number(cols[2])]
                      });
                    }
                  });
                  if (stmts.length) {
                    await nexo.db.transaction(stmts);
                    await nexo.ui.toast('已导入 ' + stmts.length + ' 条指标');
                    await render();
                  }
                } catch (err) {
                  await nexo.ui.toast(err.message || '请先在右上角菜单开启「导入文件」权限');
                }
              });

              document.getElementById('btnAiInsight').addEventListener('click', async function () {
                var outEl = document.getElementById('aiOutput');
                outEl.textContent = '正在请求 Nexo 模型生成洞察…';
                try {
                  var rows = await nexo.db.query('SELECT label, category, val FROM metrics ORDER BY val DESC');
                  var prompt = '请基于以下指标数据用 3 句简洁中文给出关键洞察与优化建议：\n' + JSON.stringify(rows);
                  var acc = '';
                  var finalRes = await nexo.models.stream({ prompt: prompt }, function (chunk) {
                    acc += chunk;
                    outEl.textContent = acc;
                  });
                  if (finalRes && finalRes.text) outEl.textContent = finalRes.text;
                } catch (err) {
                  outEl.textContent = '未能调用 AI 模型：' + (err.message || '请点击右上角「···」开启“调用宿主 AI 模型”权限');
                }
              });

              init().then(render).catch(function (err) {
                nexo.ui.toast('加载失败：' + (err.message || err));
              });
            })();
            """.trimIndent(),
            Charsets.UTF_8,
        )
    }
}

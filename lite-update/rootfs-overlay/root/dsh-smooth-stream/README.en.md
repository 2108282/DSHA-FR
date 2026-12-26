# dsh-smooth-stream

Session-scoped progressive playback and optional smooth scrolling for DeepSeek Harness. The plugin reuses official chat renderers and controls presentation timing without changing backend tool execution.

Current source version: **0.12.5**. Supports DSH 0.4.0-alpha.2 steering and empty-row markers, retains legacy bubble detection and reduces per-row observation. See the [release notes](docs/changes-0.12.5.md).

[中文](README.md) · [Documentation index](docs/README.md) · [Source tree and architecture, Chinese](docs/architecture.md) · [Development and maintenance, Chinese](docs/maintenance.md) · [MIT license](LICENSE)

## What it does

| Feature | Current behavior |
|---|---|
| Shared session playback | Response text, reasoning summaries, expanded reasoning bodies and supported native-card text share a queue and character budget |
| Protocol ordering | Successors wait for visible predecessor text to drain and for an explicit block-end or durable settlement boundary |
| Completed-turn ordering | Edited-file summaries, deliverable cards and native turn actions wait for preceding response playback; native buttons, previews and actions are retained |
| Native rendering | Official Markdown, code, image and tool-card components retain ownership of content and interaction |
| History baseline | Existing prefixes, reasoning, tools, late history, older pages and session re-entry display without replay |
| Reasoning disclosure | Live reasoning may open automatically; manual choices are respected, and queue completion does not force it closed |
| Source continuation | Appends in the same generation preserve visible text after a seal reopens; actual retries still reset playback |
| Read summaries | Native read titles appear immediately, visible file summaries stream in order, and hidden output is excluded; file actions and menus remain native |
| Tool-card ordering | Titles appear intact when their card is admitted; visible summaries stream before successors. Empty summaries during preparation or execution do not complete a card, and title-only cards retain their queue position |
| Optional follow | Smooth follow yields to the reader or host; disabling it leaves progressive text playback enabled |
| Fast fold | Detaches process rows already hidden by the host; it does not choose when turns should fold |
| Fast pipeline | Reversible instance-local optimization of compatible `animation-frame` publication paths |
| Diagnostics | Live HUD, independent custom-tuning switch, and a separate diagnostic capture/export flow |
| Empty-seat spacing | Filters empty slots and retained empty Markdown/atomic hosts in both top-level and process-group spacing |

Backend tools can still run in parallel. Presentation ordering does not serialize their execution. Images and other non-text blocks are admitted as blocks rather than revealed pixel by pixel. Native running status, process-group headings and the composer Todo panel are outside the shared text queue.

There is no guarantee of fixed FPS, zero layout cost or identical behavior on every WebView. Background throttling/freezing is controlled by the browser. Foreground events re-arm a playback clock whose callback was lost and flush pending pipeline publications. They do not force scrolling to the latest text or provide background recovery modes or batches.

## Install or upgrade

Stable installation packages are provided through GitHub Releases, with source on `main` and the corresponding version tag. This work does not publish to npm. Use the release archive, a built local directory, or an installation source explicitly targeting this version. Installing the npm package name alone does not guarantee this version.

1. Open **Plugins → Add plugin** and provide the absolute path of the built plugin directory or another source supported by the manager.
2. Follow the manager's application result for refresh/restart requirements.
3. Open **Settings → Smooth stream** and confirm the displayed version and preferences.

With `dsh` on your PATH:

```sh
dsh plugin --profile web add /absolute/path/dsh-smooth-stream-unified
```

Replace `web` with the intended profile. From a Harness checkout, use the corresponding `pnpm dsh plugin ...` command. To uninstall:

```sh
dsh plugin --profile web remove dsh-smooth-stream
```

Editing source does not update an already installed page. Git branch sources also need built `lib` files; this package has no `prepare` script to build Git installs automatically. The settings card's update action is available only for recognized upgradable npm installations; local development installs should be rebuilt and installed from the directory. A full Git checkout contains more than the installable package.

## Preferences

Open **Settings → Smooth stream**. Save edits to persist them; discard restores the saved state. New-install defaults come from the [shared settings definition](src/settings.ts); existing saved preferences take precedence.

| Preference / field | Default | Purpose |
|---|---|---|
| Enable smoothing / `enabled` | On | Master switch; off returns rendering and scrolling to Harness |
| Control scrolling / `controlScroll` | On | Off preserves progressive text playback and lets Harness own scrolling |
| Motion preference / `motionPreference` | `force-smooth` | `auto` follows system reduced-motion preferences; `force-reduced` uses native presentation |
| Auto-expand reasoning / `thinkAutoExpand` | On | Opens live reasoning, respects manual control and leaves already opened content open |
| Fast fold / `fastFold` | On | Optimizes already hidden process rows; may affect browser find-in-page for collapsed content |
| Fast pipeline / `fastPipeline` | On | Enables the compatible publication optimization |
| Keep tool introductions streaming / `keepStreamOnToolCall` | On | Off skips that text animation but retains protocol-end barriers |
| Apply saved physical tuning / `debugTuningEnabled` | Off | Independent control of saved reveal/follow parameters |
| Show diagnostics HUD / `debugEnabled` | Off | Controls HUD display; hiding it does not disable saved tuning or end an independent capture |

### Tuning

Enable the HUD to edit physical parameters. The **Apply saved physical tuning** switch determines whether custom values affect playback. Edits can be tried live; save persists them, discard restores saved values, and reset selects the debugging defaults rather than the production defaults.

| Field | Panel range | Production default | Debugging default |
|---|---|---|---|
| `revealScale` | 0.25–2 | 1 | 0.95 |
| `queuePressure` | 0–2 | 0.85 | 1.2 |
| `maxRevealCps` | 120–1000 chars/s | 600 | 330 |
| `cadenceClamp` | 1–300 chars/frame | 4 | 16 |
| `maxFrameDeltaMs` | 16–1000 ms, integer | 120 | 120 |
| `springStiffness` | 40–320 | 130 | 90 |
| `springDamping` | 8–80 | 24 | 50 |
| `springMass` | 0.5–3 | 1 | 1.2 |
| `runwayPx` | 0–120 px | 72 | 0 |
| `reserveResponseMs` | 60–600 ms | 180 | 330 |
| `backpressureMinScale` | 0.25–1 | 0.55 | 1 |

The frame time limit caps elapsed time credited to the **text budget**. It is not a refresh interval or a layout height. Character-rate and per-frame limits still apply. Follow motion uses its separate ordinary 32 ms time cap. Follow parameters require scroll ownership; a zero runway removes plugin-added reserve, not host composer clearance, safe areas or fold space.

### Capture

Start recording from the settings card, leave the settings page to reproduce the issue, then return to stop and copy JSON. Capture is independent of the HUD switch. It records queue states, frame timing, layout and scroll metrics rather than reply text. Recording lives in browser memory and is lost on refresh or unload. If copying fails after stopping, correct clipboard access and record again; stopping a second time cannot recover the old recording. Review diagnostic data before sharing it.

HUD FPS estimates `requestAnimationFrame` callback cadence, not display/compositor FPS. The HUD's copy button exports a current tuning/metrics snapshot, while the settings-card capture exports a recording.

## Runtime flow

1. The Host validates configuration, serves the settings channel and bridges startup configuration to the page.
2. The client creates an entry baseline and records block identities, protocol order and end boundaries.
3. A session-wide `SessionPlayback` decides visible character prefixes and block admission.
4. The React adapter projects response/reasoning data into official renderers; native cards join through a Text-node bridge.
5. When enabled, the follower responds to actual commits and geometry changes, then releases plugin-owned styles when disabled or disposed.

The [architecture guide](docs/architecture.md) maps these steps to source files. The [maintenance guide](docs/maintenance.md) explains Host configuration, presets, tests, packaging and release steps. Host `mode` and the three legacy speed fields are compatibility values; they do not select separate engines or effective runtime speeds. The current session path uses preset base rates of 120/110/64 chars/s for realtime/balanced/silky, further affected by active tuning and backlog.

## Troubleshooting

| Observation | Check |
|---|---|
| Custom behavior persists after hiding the HUD | The independent saved-tuning switch |
| Larger frame time limit does not make playback faster | Per-frame character and character-rate caps |
| Blank space remains with runway at zero | Space before running status versus host space after it; they have different owners |
| A tool finished while earlier text is still playing | Frontend presentation waits independently of backend execution |
| Progressive text is wanted without plugin scrolling | Keep smoothing enabled and turn scroll control off |
| Settings are unavailable or read-only | The settings error/retry state, Host channel and target profile |
| Foreground return does not jump to the latest text | Wake events recover playback and pipeline publication without forcing a scroll jump |

## Compatibility and verification

- The [manifest](package.json) removes `engines.dsh` and sets all `@deepseek-ai/dsh-*` peer ranges to `*`, so DSH version checks do not block loading. The locked test dependencies target `0.2.3-alpha.3`; host layout is tested separately.
- Node.js: `^24.22.3 || >=26.13.1`; use the pnpm version declared in the [manifest](package.json).
- See the [release notes](docs/changes-0.12.5.md) for this candidate's verification results.
- jsdom structure, selector and lifecycle assertions do not establish real-browser pixel layout or frame-rate gains. The incremental empty-state change still needs visual verification in the actual WebView.
- Historical demos, site pages and old benchmark claims do not establish the current candidate's visual behavior.

## Development

```sh
pnpm install
pnpm typecheck
pnpm test
pnpm build
```

Build produces `lib`; run `pnpm pack` separately if an archive is needed. Do not edit generated bundles by hand. See [development and maintenance](docs/maintenance.md) for the change map and focused checks.

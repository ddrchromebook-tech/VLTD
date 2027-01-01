# GPSBull-4G Official OTA Commands & Vahan Activation Reference

> **Source:** Read-only inspection of the authenticated GPSBull IoT / OTA Dealer Portal (`https://iotportal.gpsbull.com:8443/ota`, `/ota/send`, `/ota/logs`, `/ota/remote`, `/activation`) and observed device ACK history.  
> **Note:** All device/user identifiers (`<IMEI>`, `<ICCID>`, `<VRN>`, `<6-digit-code>`, `<MOBILE>`) are redacted placeholders. Multiple manual commands can be chained in one transmission by placing one command per line — the portal joins lines with `#` into the wire format (e.g., `SETIP1,<host>,<port>#SETIP2,<host>,<port>`).

---

## 1. Official Saved Command Sets (`/ota/send`)

The **Command set** dropdown (`GET /api/v1/command-sets`) contains `(Manual entry)` plus **7 official saved Command Sets**:

| # | Exact Display Label | DOM `value` | Prefilled Command / Wire Format | Form Fields & Notes |
|---|---|---|---|---|
| 0 | `(Manual entry)` | `__manual__` | *(Free text; placeholder `e.g. GETSTATUS`)* | **Target IMEIs** + **Command** textarea (one command per line, joined with `#`) |
| 1 | `DEVRESET` | `8` | `SETDEVRESET` | **Target IMEIs** + editable Command (`SETDEVRESET`) — soft device reboot |
| 2 | `GETSTATS` | `1` | `GETSTATS` | **Target IMEIs** + editable Command (`GETSTATS`) — full live device stats |
| 3 | `Panic Trigger` | `16` | `SETSOSTRIGGER` | **Target IMEIs** + editable Command (`SETSOSTRIGGER`) — triggers SOS / Emergency ON |
| 4 | `Set VRN (Bulk)` | `10` | Per-row `SETVRN <VRN>` | Bulk upload (`.xlsx` / `.xls` / `.csv`, 2 columns: IMEI & Vehicle No, up to 10,000 rows) |
| 5 | `SETIP1=GPSBULL` | `4` | `SETIP1,tracktcp.gpsbull.com,5179` | **Target IMEIs** + editable Command — sets primary GPSBull tracking server |
| 6 | `SETVRN` | `15` | Per-row `SETVRN <VRN>` | Identical bulk Excel VRN upload mode as `Set VRN (Bulk)` |
| 7 | `VLTD Activation` | `9` | `ACTV,<6-digit-code>,<State>` *(server expands with vendor mobile)* | **Target IMEIs** + **State \*** (9 options) + **Unique code \*** (6 digits). Read-only preview: `ACTV,______` |

### Supported States in `VLTD Activation` (`value="9"`)
Exact spellings used by GPSBull's UI dropdown:
1. `Haryana`
2. `Gujrat` *(spelled without second `a` in GPSBull UI)*
3. `Punjab`
4. `Nagaland`
5. `Jharkhand`
6. `Daman and Diu`
7. `Arunanchal` *(spelled with extra `n` in GPSBull UI)*
8. `Assam`
9. `DN`

---

## 2. Complete Catalog of Official GPSBull-4G Manual OTA Commands

### A. Status, Diagnostics & Session Probes
| Command / Syntax | Purpose | Observed Device ACK Shape |
|---|---|---|
| `GETSTATS` | Full device stats snapshot (mains/battery voltage, IP1–IP5, LTE signal, eSIM/operator, `INT1`/`INT3`/`INTEMG`, `REC`, `OBD`, GPS fix/satellites, `SOS`, `TAMP`, `Prt`, `BOX`, `SEQ`) | Multi-line text:<br>`GPSBULL0,45L,GET:STATS,IMEI:<IMEI>`<br>`ICCID:<ICCID>`<br>`MAINS:25.7V,BAT:4.0V`<br>`IP1:...` / `IP2:...(SOS)` / `IP3:...`<br>`SIG:14,LTE:PDP,1,3,`<br>`ESIM:E3,PRF:1,3,AIRT`<br>`INT1:15,120,3600,600,60(OBD)`<br>`INT3:15,120,3600,600`<br>`INTEMG:10`<br>`REC:0,0,0,` / `OBD:0`<br>`GPS:OK,FIX:1,SAT:42`<br>`SOS:0,TAMP:1`<br>`Prt:MMI,NIC` / `BOX:0` / `SEQ:000265` |
| `GETSTATS,IP` | Compact IP / signal / eSIM stats subset | Compact multi-line block (`IMEI`, `ICCID`, `MAINS`/`BAT`, `IP1`–`IP4`, `SIG`/`LTE`, `ESIM`, `SEQ`) |
| `GETSTATS,INT` | Query configured reporting intervals | *(Recognized by portal formatter; not seen in dealer logs)* |
| `GETVRN` | Query stored Vehicle Registration Number | *(Recognized by portal formatter; not seen in dealer logs)* |
| `GETLIVE` | Online session probe sent automatically by `/ota/remote` (`Remote Access`) on connect (up to 6× every 5s) | *(Session liveness probe)* |

*(Note: `GETSTATUS` appears only as placeholder example text in `/ota/send`; the actual status command used by the portal and devices is `GETSTATS`.)*

### B. Emergency / Panic, Reporting Intervals, Server IPs & Protocol
| Command / Syntax | Purpose & Parameters | Observed Device ACK Shape |
|---|---|---|
| `SETSOSTRIGGER` | Triggers SOS / Emergency ON alert on the real physical device (`Panic Trigger`, `value="16"`) | *(Official saved Command Set; 0 prior rows in dealer logs)* |
| `SETEMGINT` | Sets emergency mode reporting interval in seconds (`INTEMG`, default observed: `10` sec) | *(Recognized by portal config/formatter)* |
| `SETREPORT1`..`SETREPORT5` | Sets packet reporting intervals per IP slot (seconds):<br>• `INT1` (IP1): `active,normal,standby,health,obd` (5 values; observed default: `15,120,3600,600,60`)<br>• `INT3` / `INT4` (IP3/IP4): `active,normal,standby,health` (4 values; observed default: `15,120,3600,600`)<br>• `INT5` (IP5): optional | *(Recognized by portal config/formatter)* |
| `SETIP1,<host>,<port>` .. `SETIP5,<host>,<port>` | Configures backend host & port:<br>• `IP1`: Primary backend (e.g., `SETIP1,tracktcp.gpsbull.com,5179`)<br>• `IP2`: **SOS / Emergency server**<br>• `IP3`–`IP5`: State / secondary backends | `SET:IP3,<host>,<port>#`<br>`SET:IP4,<host>,<port>#`<br>Chained: `SET:IP1,<host>,<port>#SET:IP2,<host>,<port>#` |
| `SETPRT` | Sets protocol tokens for `(IP1, IP3, IP4, IP5)` (e.g., `NIC,NIC,NIC,NIC`; seen in `GETSTATS` as `Prt:MMI,NIC`) | *(Recognized by portal config/formatter)* |

### C. Activation, Vehicle Number, Reset & Memory
| Command / Syntax | Purpose | Observed Device ACK Shape |
|---|---|---|
| `ACTV,<6-digit-code>,<State>` | VLTD Activation SMS trigger (server appends vendor mobile) | `OK` |
| `SETVRN <VRN>` | Sets Vehicle Registration Number (space-separated) | `SET:VRN,<VRN>#` |
| `SETDEVRESET` | Soft device reboot / restart (`DEVRESET`, `value="8"`) | *(Official saved Command Set)* |
| `SETFACTORYRESET` | Factory resets device configuration | `SET:FACTORYRESET,OK#` |
| `CLRMEM` | Clears buffered / stored memory records on device *(does NOT clear SOS/Emergency state)* | `CLR:MEMORY,OK` |

### D. Unsupported / Restricted Commands
- **`SETFOTA <filename>`**: Returns **`UNKNOWN_CMD`** when sent manually (firmware updates use the Batch FOTA workflow at `/ota/batch`).
- **`UNLOCKHW` / `SETHWLOCK` / `LOCKHW`**: Admin-only restricted commands for IP4/IP5 hardware lock (hidden from dealer accounts).

---

## 3. Mapping to Vahan Parivahan (`https://vahan.parivahan.gov.in`) 7 Activation Checks (`vltdactivation.xhtml`)

| Vahan Check | Official GPSBull OTA Command Available? | Exact Command & Practical Reality |
|---|---|---|
| **1. `E-SIM`** | Auto-polled (Vahan / telecom sync) | Provisioned via GPSBull `/activation` (eSIM Activation / Top-Up / Renewal); polled on Vahan until green. |
| **2. `ACTV SMS`** | **Yes (Direct)** | `ACTV,<6-digit-code>,<State>` via `VLTD Activation` (`value="9"`). **Already automated in VLTD Automation app.** |
| **3. `Login`** | **Indirect only** | No direct `LOGIN` trigger command exists. Sending **`SETDEVRESET`** (`value="8"`) reboots the device so it reconnects TCP and sends a fresh Login packet. |
| **4. `PVT`** | **No direct trigger (interval configurable)** | No on-demand `PVT` / `POLL` / `PING` command exists. Sent automatically per `SETREPORT1`–`SETREPORT5` (`active=15s`, `normal=120s`, `standby=3600s`) once GPS fix (`FIX:1`) is acquired. |
| **5. `Health`** | **No direct trigger (interval configurable)** | No on-demand `HEALTH` packet trigger exists. Controlled by the **4th field** of `SETREPORT1`–`SETREPORT5` (observed default: **`600` seconds = 10 minutes**). *(Note: `GETSTATS` returns an OTA status reply, not an AIS-140 Health packet to Vahan.)* |
| **6. `EMR ON`** | **Yes (Direct)** | **`SETSOSTRIGGER`** via `Panic Trigger` (`value="16"`). Emergency packet interval is `INTEMG` (default `10s`) to `IP2`. |
| **7. `EMR OFF`** | **No** | **No official Panic/Emergency OFF or clear OTA command exists** in the portal Command Sets, frontend formatter, `Remote Access` UI, or dealer logs. Clearing emergency mode requires the AIS-140 server clear response, physical panic button sequence, or testing whether `SETDEVRESET` clears emergency state on your firmware. |

---

## 4. Realistic End-to-End Time Estimates (Via Official OTA Commands)

Assuming the physical GPSBull-4G device is powered ON, has active LTE (`LTE:PDP`), and has open-sky GPS lock (`GPS:OK,FIX:1`):

| Step / Check | Method / Default Interval | Approx. Time |
|---|---|---|
| **E-SIM Details** | Telecom / Vahan sync | **0 – 60 sec** *(instant if already synced)* |
| **ACTV SMS** | `VLTD Activation` (`ACTV,<code6>,<State>`) | **30 – 90 sec** *(~10–30s OTA ACK + ~15–60s Vahan update)* |
| **Login & PVT** | Automatic or after `SETDEVRESET` reboot | **15 sec – 2 min** *(PVT active `15s`, idle `120s`; reboot ~45–60s)* |
| **Health** | Default `600s` (10 min) interval | **1 – 10 min** *(may arrive sooner right after boot, else up to 10 min)* |
| **EMR ON** | `Panic Trigger` (`SETSOSTRIGGER`, `INTEMG=10s`) | **15 – 45 sec** |
| **EMR OFF** | No official OTA clear command | **Manual / Firmware-dependent** *(physical SOS button, server clear, or test `SETDEVRESET`)* |

### Overall Totals & Bottlenecks
- **Best case** *(open-sky GPS fix + Health arrives on boot)*: **~2 – 4 minutes** (excluding manual `EMR OFF` verification).
- **Normal case** *(waiting for default 10-minute `Health` interval)*: **~5 – 12 minutes**.
- **Common delays:**
  1. **Indoor / Weak GPS (`FIX:0`):** `PVT` waits until the device gets a satellite fix outdoors.
  2. **Weak LTE / Queued OTA:** Commands stay `queued` until the device reconnects (30s – 2+ min).
  3. **`EMR OFF`:** Because no official SOS-clear OTA command exists in GPSBull's portal, 7/7 completion still depends on verifying how your GPSBull-4G firmware clears emergency state after `SETSOSTRIGGER` (or using the physical panic button).

---

## 5. GPSBull `/ota` Portal Views Summary

- **`/ota/status` (`My Device Status`)**: KPI cards, device search/filter grid, watchlist, per-device command history.
- **`/ota/send` (`Send Command`)**: Command Set selector, manual `#`-chained command sender, and Recent Commands table.
- **`/ota/logs` (`Device Logs`)**: Full historical OTA command & ACK log (supports filtering by command prefix & date range).
- **`/ota/remote` (`Remote Access`)**: Real-time SignalR live console (sends `GETLIVE` on connect; uses the same 7 official Command Sets + manual input).
- **`/ota/batch` (`Batch FOTA`)**: Firmware update jobs & FOTA overview.
- **`/ota/campaigns` (`Bulk Campaigns`)** & **`/ota/vehicles` (`Vehicle Status`)**: Bulk OTA campaign and vehicle status tracking.
- **`/activation` (`eSIM Activation`)**: Wallet-billed telecom eSIM Activation, Top-Up, and Renewal wizard (no OTA device commands).

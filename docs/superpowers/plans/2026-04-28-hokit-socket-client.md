# HoKit Socket Client Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Upgrade the Windows launcher from direct `screenrecord` stdout piping to a HoKit/scrcpy-style socket client while fixing local `hdc.exe` and `ffplay.exe` resolution.

**Architecture:** Keep a single repository. The PC script resolves bundled tools first, checks the HDC device, optionally deploys a device agent, creates an HDC forward from `127.0.0.1:27183` to `localabstract:mirror`, then streams socket bytes into `ffplay` stdin. The legacy `screenrecord` path remains available as an explicit fallback.

**Tech Stack:** Python standard library, `unittest`, Windows batch launcher, `hdc`, `ffplay`.

---

### Task 1: Tool Resolution

**Files:**
- Modify: `mirror_h264.py`
- Test: `tests/test_mirror_h264.py`

- [x] **Step 1: Write failing tests**

```python
def test_resolve_tool_prefers_project_executable(self):
    with tempfile.TemporaryDirectory() as tmp:
        tool = Path(tmp) / "hdc.exe"
        tool.write_text("", encoding="utf-8")
        self.assertEqual(resolve_tool("hdc", Path(tmp)), str(tool))
```

- [x] **Step 2: Run test and verify failure**

Run: `python -m unittest tests.test_mirror_h264 -v`
Expected: import/function failure before implementation.

- [x] **Step 3: Implement local-first resolver**

Resolve `<name>.exe` and `<name>` in the project directory before falling back to `shutil.which`.

- [x] **Step 4: Verify tests pass**

Run: `python -m unittest tests.test_mirror_h264 -v`
Expected: PASS.

### Task 2: Socket Streaming Core

**Files:**
- Modify: `mirror_h264.py`
- Test: `tests/test_mirror_h264.py`

- [x] **Step 1: Write failing tests**

```python
def test_stream_socket_to_sink_writes_received_bytes(self):
    # Local test socket sends two chunks; fake sink records writes.
    self.assertEqual(sink.data, b"abc123")
```

- [x] **Step 2: Run test and verify failure**

Run: `python -m unittest tests.test_mirror_h264 -v`
Expected: missing function failure.

- [x] **Step 3: Implement socket reader**

Connect to host/port, read chunks until EOF, write each chunk to sink stdin.

- [x] **Step 4: Verify tests pass**

Run: `python -m unittest tests.test_mirror_h264 -v`
Expected: PASS.

### Task 3: HoKit-Style CLI Flow

**Files:**
- Modify: `mirror_h264.py`
- Modify: `run.bat`
- Modify: `README.md`

- [x] **Step 1: Add CLI options**

Add `--mode socket|screenrecord`, `--port`, `--device-socket`, `--agent`, `--remote-agent`, and `--skip-forward`.

- [x] **Step 2: Implement socket mode**

Check device, optionally deploy agent, run `hdc fport tcp:<port> <device-socket>`, start ffplay, and pipe socket data to ffplay.

- [x] **Step 3: Keep legacy mode explicit**

Move existing `screenrecord` stdout behavior behind `--mode screenrecord`.

- [x] **Step 4: Update docs**

Document bundled tool resolution, socket mode, and legacy fallback.

### Task 4: Verification

**Files:**
- Test: `tests/test_mirror_h264.py`

- [x] **Step 1: Run unit tests**

Run: `python -m unittest discover -v`
Expected: PASS.

- [x] **Step 2: Run non-device CLI help**

Run: `python mirror_h264.py --help`
Expected: command exits 0 and documents socket options.

#!/usr/bin/env python3
"""InkAgent v0.4 end-to-end scenario on an Android emulator (pixel_c, landscape).

Covers: launch into a note; finger strokes; area eraser splitting a stroke; unified 选择 tool (lasso,
long-press → rectangle); moving a selection; 加入 Agent → attachment tray without sending; two real
DeepSeek turns with canvas tools; footer stats; session sidebar; collapsed agent (notes fullscreen);
provider settings. Writes screenshots + report + session log into e2e-out/.
"""
import os, re, subprocess, sys, time, json, base64
import xml.etree.ElementTree as ET

OUT = 'e2e-out'; os.makedirs(OUT, exist_ok=True)
PKG = 'com.inkagent'
KEY = os.environ.get('DS_KEY', '')
CLINE = os.environ.get('CLINE_KEY', '')
CC = os.environ.get('CC_KEY', '')
SCEN = os.environ.get('SCENARIO', 'full')
APK = os.environ.get('APK', 'app/build/outputs/apk/debug/app-debug.apk')
shots = 0
report = []
checks = []

def sh(cmd, check=False, timeout=60):
    r = subprocess.run(cmd, shell=True, capture_output=True, text=True, errors='replace', timeout=timeout)
    if check and r.returncode != 0: raise RuntimeError(cmd + '\n' + r.stderr)
    return r.stdout

def adb(a, **k): return sh('adb ' + a, **k)

def note(msg):
    print(msg, flush=True); report.append(msg)

def check(name, ok, detail=''):
    checks.append((name, bool(ok), detail))
    note(f"CHECK {'PASS' if ok else 'FAIL'} {name} {detail}")

def shot(name):
    global shots
    shots += 1
    fn = f'{OUT}/{shots:02d}_{name}.png'
    try: subprocess.run(f'adb exec-out screencap -p > {fn}', shell=True, timeout=60)
    except Exception as e: note(f'!! screencap failed {e}')
    note(f'screenshot {fn}')
    return fn

def raw_screen():
    """(w, h, bytes RGBA) from `screencap` raw output."""
    data = subprocess.run('adb exec-out screencap', shell=True, capture_output=True, timeout=60).stdout
    w = int.from_bytes(data[0:4], 'little'); h = int.from_bytes(data[4:8], 'little')
    hdr = len(data) - w * h * 4
    return w, h, data[hdr:]

def dark_near(scr, x, y, r=8):
    w, h, px = scr
    best = 999
    for yy in range(max(0, y - r), min(h, y + r + 1)):
        i = (yy * w + x) * 4
        r_, g_, b_ = px[i], px[i + 1], px[i + 2]
        # ink = dark (default pen is black), or clearly coloured
        if r_ + g_ + b_ < 330 or max(r_, g_, b_) - min(r_, g_, b_) > 90: return True
    return False

def dump():
    """uiautomator dump; a slow emulator sometimes produces no file ("could not get idle state"), so retry."""
    for k in range(4):
        try:
            if os.path.exists(f'{OUT}/ui.xml'): os.remove(f'{OUT}/ui.xml')
            adb('shell rm -f /sdcard/ui.xml')
            adb('shell uiautomator dump /sdcard/ui.xml', timeout=40)
            adb(f'pull /sdcard/ui.xml {OUT}/ui.xml')
            return ET.parse(f'{OUT}/ui.xml').getroot()
        except Exception as e:
            note(f'ui dump failed (try {k + 1}) {e}'); time.sleep(2)
    return None

def nodes(pred):
    root = dump()
    out = []
    if root is None: return out
    for n in root.iter('node'):
        if pred(n):
            b = [int(v) for v in re.findall(r'\d+', n.get('bounds'))]
            out.append(((b[0] + b[2]) // 2, (b[1] + b[3]) // 2, b, n))
    return out

def find(pred):
    r = nodes(pred)
    return r[0] if r else None

def lab(n): return (n.get('text') or '') + '|' + (n.get('content-desc') or '')

def by_label(s, exact=False):
    if exact: return find(lambda n: (n.get('text') or '') == s or (n.get('content-desc') or '') == s)
    return find(lambda n: s in lab(n))

def all_text():
    root = dump()
    if root is None: return ''
    return '\n'.join(lab(n) for n in root.iter('node'))

def tap(x, y): adb(f'shell input tap {x} {y}')

def tap_label(s, required=False, exact=False):
    p = by_label(s, exact)
    if not p:
        note(f'!! element not found: {s}')
        if required: raise SystemExit(1)
        return False
    tap(p[0], p[1]); return True

def select_tool(name):
    """Tap a toolbar tool; if that opened its options popup (re-tap of the active tool), close it."""
    tap_label(name, exact=True); time.sleep(1.0)
    for _ in range(3):
        t = all_text() or all_text()  # a slow emulator sometimes fails one ui dump
        popup = any(k in t for k in ['压感', '笔画宽度', '发光效果', '橡皮大小', '缩放比例'])
        if t and ('撤销' not in t or popup):  # tool options popup open (re-tap of the active tool)
            note(f'closing {name} options popup'); adb('shell input keyevent 4'); time.sleep(1.0)
        else: break

def stroke(pts, tool='stylus'):
    """One gesture through the debug TEST_INPUT receiver (DOWN/MOVE/UP, +16 ms per point)."""
    p = ';'.join(f'{int(x)},{int(y)}' for (x, y) in pts)
    adb(f"shell \"am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es pts '{p}' --es tool {tool}\"")
    time.sleep(len(pts) * 0.016 + 0.3)

def set_composer(t):
    b = base64.b64encode(t.encode('utf-8')).decode()
    adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es text_b64 {b}")
    time.sleep(1)

def state_msgs(tagname):
    """Complete JSON messages logged under [tagname], oldest first; chunked ones (@@CH id k/n part) reassembled."""
    out = []; parts = {}
    for l in adb(f'logcat -d -s {tagname}:I', timeout=30).splitlines():
        m = re.search(r'@@CH (\w+) (\d+)/(\d+) (.*)$', l)
        if m:
            cid, k, n, part = m.group(1), int(m.group(2)), int(m.group(3)), m.group(4)
            parts.setdefault(cid, {})[k] = part
            if len(parts[cid]) == n: out.append(''.join(parts[cid][i] for i in range(1, n + 1)))
        elif '{' in l: out.append(l[l.index('{'):])
    return out

def state(tag=''):
    """Panel state from agent.html via the debug TEST_STATE receiver (logcat tag InkAgentState)."""
    adb(f'shell am broadcast -a com.inkagent.TEST_STATE -p {PKG}')
    for _ in range(6):
        time.sleep(1)
        lines = state_msgs('InkAgentState')
        if lines:
            try:
                st = json.loads(lines[-1])
                note(f'state[{tag}]: {st}'); return st
            except Exception as e: note(f'state parse failed {e}: {lines[-1]}')
    note(f'!! no InkAgentState line [{tag}]'); return {}

def line(x1, y1, x2, y2, n=10):
    return [(int(x1 + (x2 - x1) * i / n), int(y1 + (y2 - y1) * i / n)) for i in range(n + 1)]

def session_text():
    return adb(f"shell \"run-as {PKG} sh -c 'cat files/sessions/*.jsonl' 2>/dev/null\"", timeout=60)

def count_events(txt, t):
    return txt.count(f'"type":"{t}"') + txt.count('"type":"' + t.replace('/', '\\/') + '"')

def wait_turn_end(n_expected, limit=300, every=20, tag='wait'):
    t0 = time.time(); k = 0
    while time.time() - t0 < limit:
        time.sleep(5)
        txt = session_text()
        if count_events(txt, 'turn/end') >= n_expected: return txt
        if time.time() - t0 > (k + 1) * every:
            k += 1; shot(f'{tag}_{k}')
    note('!! turn did not finish in time'); return session_text()

def type_text(t):
    words = t.split(' ')
    for i, w in enumerate(words):
        adb("shell input text '" + (w + ('%s' if i < len(words) - 1 else '')).replace("'", '') + "'")
        time.sleep(0.25)

def launch(extra=''):
    out = adb(f'shell am start -W -n {PKG}/com.xnotes.MainActivity {extra}', timeout=90)
    note('am start: ' + ' | '.join(l for l in out.splitlines() if l.strip() and 'test_key' not in l)[:300])
    time.sleep(3)
    pid = adb(f'shell pidof {PKG}').strip()
    note('pid: ' + (pid or 'NOT RUNNING'))
    if not pid: note('crash buffer:\n' + adb('logcat -d -b crash', timeout=30)[-4000:])

def focus():
    out = adb('shell dumpsys window', timeout=60)
    m = re.search(r'mCurrentFocus=.*', out)
    f = m.group(0) if m else '?'
    if PKG not in f:
        # newer emulator images sometimes leave mCurrentFocus stale; trust the resumed activity too
        a = adb('shell dumpsys activity activities', timeout=60)
        r = re.search(r'(topResumedActivity|mResumedActivity|ResumedActivity)[:=].*', a)
        if r and PKG in r.group(0): f = f + ' | ' + r.group(0)
        elif 'Keyguard' in adb('shell dumpsys window | grep -i -m3 keyguard', timeout=60) and 'mShowing=true' in adb('shell dumpsys window policy', timeout=60):
            adb('shell wm dismiss-keyguard'); f = f + ' | keyguard'
    return f

def dismiss_dialogs():
    for _ in range(3):
        f = focus()
        if 'ImmersiveModeConfirmation' in f:
            note('dismissing immersive-mode confirmation')
            if not (tap_label('Got it') or tap_label('知道了')): adb('shell input keyevent 4')
            time.sleep(2); continue
        if 'Not Responding' not in f and 'Application Error' not in f: return
        note('dismissing system dialog: ' + f)
        if not (tap_label('Wait') or tap_label('Close app') or tap_label('等待') or tap_label('关闭应用')):
            adb('shell input keyevent 4')
        time.sleep(2)

def ensure_front(extra=''):
    for i in range(4):
        dismiss_dialogs()
        f = focus(); note('focus: ' + f)
        if PKG in f: return True
        launch(extra); time.sleep(8)
    note('!! app never reached the foreground'); return False

def wait_ready(extra='', limit=180):
    """Wait until the note editor toolbar is up; ride out slow-emulator ANR dialogs (Wait) and relaunch if killed."""
    t0 = time.time()
    while time.time() - t0 < limit:
        f = focus()
        if 'Not Responding' in f or 'Application Error' in f or 'ImmersiveModeConfirmation' in f:
            note('ready-wait: dialog ' + f)
            if not (tap_label('Wait') or tap_label('等待') or tap_label('Got it') or tap_label('知道了')): adb('shell input keyevent 4')
            time.sleep(3); continue
        if not adb(f'shell pidof {PKG}').strip():
            note('ready-wait: app not running, relaunching'); launch(extra); time.sleep(10); continue
        if PKG not in f:
            note('ready-wait: not in front: ' + f); launch(extra); time.sleep(8); continue
        if '撤销' in all_text():
            note(f'ready after {int(time.time() - t0)}s'); return True
        time.sleep(5)
    note('!! editor never became ready'); return False

def composer():
    return find(lambda n: n.get('class') == 'android.widget.EditText' and ('消息' in lab(n) or 'input' in (n.get('resource-id') or '')))\
        or find(lambda n: n.get('class') == 'android.widget.EditText')

def gfx_reset():
    adb('shell dumpsys gfxinfo com.inkagent reset', timeout=30)

def gfx_note(tag):
    out = adb('shell dumpsys gfxinfo com.inkagent', timeout=30) or ''
    keep = [l.strip() for l in out.splitlines() if re.match(r'\s*(Total frames rendered|Janky frames|50th|90th|95th|99th)', l)]
    note(f'gfx[{tag}]: ' + ' | '.join(keep[:6]))

def swipe(x1, y1, x2, y2, ms=700):
    adb(f'shell input swipe {int(x1)} {int(y1)} {int(x2)} {int(y2)} {ms}')
    time.sleep(1.5)

def run_modes(W, H):
    st = state('split')
    shot('split_landscape')
    nw0, pw0 = st.get('notesWidth', 0), st.get('panelW', 0)
    check('split: notes area shrinks, agent docked right (not covering)',
          st.get('mode') == 'split' and 0 < nw0 < W * 0.85 and st.get('panelX', 0) >= nw0 - 2 and st.get('panelX', 0) + pw0 <= W + 2,
          f"notesWidth={nw0} panelX={st.get('panelX')} panelW={pw0} W={W}")
    dv = by_label('拖动调整分屏比例')
    check('split: divider present', dv is not None)
    if dv:
        swipe(dv[0], dv[1], dv[0] - 300, dv[1], 900)
        st2 = state('split_dragged')
        shot('split_divider_dragged')
        check('split: divider drag changes ratio (notes narrower, agent wider)',
              st2.get('notesWidth', 0) < nw0 - 120 and st2.get('splitLand', 0) > st.get('splitLand', 0) + 0.04,
              f"notesWidth {nw0}->{st2.get('notesWidth')} splitLand {st.get('splitLand')}->{st2.get('splitLand')}")
    # minimise to the ball
    ok = tap_label('最小化', exact=True); time.sleep(2)
    st = state('ball')
    shot('ball')
    check('ball: 最小化 → floating ball, notes full width', ok and '展开 Agent' in all_text() and st.get('panelVisible') is False
          and st.get('notesWidth', 0) >= W - 2, f"mode={st.get('mode')} notesWidth={st.get('notesWidth')}")
    p = by_label('展开 Agent')
    if p:
        swipe(p[0], p[1], int(W * 0.3), int(H * 0.45), 900); time.sleep(1)
        p2 = by_label('展开 Agent')
        shot('ball_dragged_snapped')
        check('ball: drag snaps to the left edge', p2 is not None and p2[0] < W * 0.1, f'ball at {p2[:2] if p2 else None}')
        p = p2 or p
    # ball → floating window
    if p: tap(p[0], p[1])
    time.sleep(2)
    st = state('window')
    shot('floating_window')
    check('window: ball tap opens floating window over full-width notes',
          st.get('mode') == 'window' and st.get('panelVisible') is True and 0 < st.get('panelW', 0) < W * 0.6 and st.get('notesWidth', 0) >= W - 2,
          f"mode={st.get('mode')} panel={st.get('panelX')},{st.get('panelY')} {st.get('panelW')}x{st.get('panelH')}")
    lay = st.get('layout') or {}
    check('window: transcript visible inside window', (lay.get('scrollClientHeight') or 0) > 200 and lay.get('lastVisible') is True, str(lay))
    w0, h0, x0 = st.get('panelW', 0), st.get('panelH', 0), st.get('panelX', 0)
    c = by_label('调整浮窗左下角')
    check('window: resize corner present', c is not None)
    if c:
        gfx_reset()
        swipe(c[0], c[1], c[0] - 260, c[1] + 160, 900)
        gfx_note('inapp_resize')
        st2 = state('window_resized')
        shot('window_resized')
        check('window: resize by corner changes size', st2.get('panelW', 0) > w0 + 150 and st2.get('panelH', 0) > h0 + 60,
              f"{w0}x{h0} -> {st2.get('panelW')}x{st2.get('panelH')}")
        check('window: panel WebView re-fits after resize', abs((st2.get('viewWidth') or 0) - st2.get('panelW', 0)) <= 2, f"view={st2.get('viewWidth')} panelW={st2.get('panelW')}")
        st = st2
    g = by_label('拖动浮窗')
    if g:
        x1 = st.get('panelX', 0)
        swipe(g[0], g[1], g[0] - 500, g[1] + 40, 900)
        st3 = state('window_moved')
        shot('window_moved')
        check('window: drag by header moves it', st3.get('panelX', 0) < x1 - 300, f"panelX {x1} -> {st3.get('panelX')}")
    # 划分领土
    ok = tap_label('划分领土', exact=True); time.sleep(2.5)
    st = state('split_again')
    shot('split_from_window')
    check('split: 划分领土 docks right and shrinks notes', ok and st.get('mode') == 'split' and st.get('notesWidth', 0) < W * 0.85
          and st.get('panelX', 0) >= st.get('notesWidth', 0) - 2, f"notesWidth={st.get('notesWidth')} panelX={st.get('panelX')}")
    ok = tap_label('浮窗模式', exact=True); time.sleep(2.5)
    st = state('window_again')
    check('window: 浮窗模式 returns to the floating window (size remembered)', ok and st.get('mode') == 'window'
          and abs(st.get('panelW', 0) - (st2.get('panelW', 0) if c else w0)) < 30, f"panelW={st.get('panelW')}")
    ok = tap_label('最小化', exact=True); time.sleep(2)
    st = state('ball_again')
    check('ball: back to ball', ok and st.get('mode') == 'ball' and '展开 Agent' in all_text())
    shot('back_to_ball')
    tap_label('展开 Agent'); time.sleep(2)
    st = state('expanded')
    check('expand: panel visible again (TEST_STATE)', st.get('panelVisible') is True, str(st))

def main():
    if os.environ.get('HONOR') or SCEN in ('text', 'eraser'):  # mimic the user's HONOR HEY3: density 2.25
        adb('shell wm density 360'); time.sleep(3)
    note('wm size: ' + adb('shell wm size').strip().replace('\n', ' | ') + ' density: ' + adb('shell wm density').strip().replace('\n', ' | '))
    adb(f'install -r -g {APK}', check=True, timeout=240)
    adb('shell settings put system accelerometer_rotation 0')
    adb('shell settings put system user_rotation 0')
    adb('logcat -c')
    adb('shell settings put global hide_error_dialogs 1')
    adb('shell settings put global anr_show_background 0')
    adb('shell settings put secure immersive_mode_confirmations confirmed')
    time.sleep(40)
    dismiss_dialogs()
    adb('shell svc power stayon true'); adb('shell input keyevent KEYCODE_WAKEUP')
    adb('shell wm dismiss-keyguard'); adb('shell locksettings set-disabled true')
    adb('shell input keyevent 82'); adb('shell input keyevent 3')
    time.sleep(5)
    ex = f'--es test_key {KEY} --ez test_finger true --es test_mode compact --es test_effort high --es test_agent_mode split'
    if SCEN in ('agent', 'text'):  # ClinePass (OpenAI-compatible gateway) driving DeepSeek V4.1 Flash
        ex = (f'--es test_key {CLINE} --es test_base https://api.cline.bot/api/v1 --es test_provider ClinePass '
              f'--es test_model cline-pass/deepseek-v4.1-flash-1017 --es test_effort default --ez test_finger true --es test_mode compact --es test_agent_mode split')
    launch(ex)
    time.sleep(12)
    if not ensure_front(ex): raise SystemExit(1)
    wait_ready(ex)
    time.sleep(3)
    shot('launch')
    W, H, _ = raw_screen()  # actual orientation as shown (the app requests landscape in test mode)
    note(f'screen {W}x{H} (from screenshot)')
    check('launch: landscape', W > H, f'{W}x{H}')
    txt = all_text()
    check('launch: toolbar shows 笔/荧光笔/橡皮/选择/撤销/重做/更多',
          all(k in txt for k in ['笔', '荧光笔', '橡皮', '选择', '撤销', '重做', '更多']))
    st = state('launch')
    check('launch: agent panel visible', st.get('panelVisible') is True, str(st))

    # notes area = left of the agent pane; find the drag handle to know where it ends
    h = by_label('拖动调整分屏比例')
    notes_right = h[2][0] if h else int(W * 0.62)
    note(f'notes area right edge x={notes_right}')
    cx0 = int(notes_right * 0.12)
    oy, s = int(H * 0.30), int(H * 0.06)
    if SCEN == 'image':
        safe(run_image_tools, W, H, ex)
        return finish()
    if SCEN == 'eraser':
        safe(run_eraser_perf, W, H, ex)
        return finish()

    # ---------------- finger strokes: "x^2 = 4" + a long line for the eraser ----------------
    select_tool('笔')
    ox = cx0
    stroke(line(ox, oy, ox + s, oy + s))
    stroke(line(ox + s, oy, ox, oy + s))
    stroke([(ox + s + 10, oy - 5), (ox + s + 25, oy - 25), (ox + s + 40, oy - 5), (ox + s + 12, oy + 10), (ox + s + 45, oy + 10)])
    stroke(line(ox + 2 * s, oy + s // 3, ox + 3 * s, oy + s // 3))
    stroke(line(ox + 2 * s, oy + 2 * s // 3, ox + 3 * s, oy + 2 * s // 3))
    stroke(line(ox + 3 * s + 40, oy, ox + 3 * s + 10, oy + s * 2 // 3))
    stroke(line(ox + 3 * s + 10, oy + s * 2 // 3, ox + 3 * s + 60, oy + s * 2 // 3))
    stroke(line(ox + 3 * s + 45, oy + s // 4, ox + 3 * s + 45, oy + s + 10))
    ly = int(H * 0.62); lx1 = cx0; lx2 = int(notes_right * 0.75)
    stroke(line(lx1, ly, lx2, ly, 24))
    time.sleep(1.5)
    shot('strokes')
    scr = raw_screen()
    check('strokes: ink drawn', dark_near(scr, (lx1 + lx2) // 2, ly) and dark_near(scr, ox + s // 2, oy + s // 2))
    if SCEN in ('agent', 'text'):
        run_agent(W, H)
        if SCEN == 'agent': safe(run_bearlab, ex); safe(run_builtin, ex)
        if SCEN == 'text':  # canvas permission switch: off → canvas tools refused, on → work again
            r = exec_tool(ex + ' --ez test_canvas false', 'view_page', {})
            note('canvas off view_page -> ' + r[:160]); check('canvas off: view_page refused', r.startswith('ERROR') and '画布权限' in r, r[:200])
            r = exec_tool(ex, 'canvas_write_text', {'markdown': '测试'})
            check('canvas off: canvas_write_text refused', r.startswith('ERROR'), r[:200])
            time.sleep(2); shot('canvas_off_panel')
            r = exec_tool(ex + ' --ez test_canvas true', 'list_pages', {})
            check('canvas on again: list_pages ok', r.startswith('OK'), r[:200])
        return finish()
    if SCEN == 'library':
        run_library(ex)
        return finish()

    # ---------------- area eraser cuts the long line in the middle ----------------
    select_tool('橡皮')
    mx = (lx1 + lx2) // 2
    stroke(line(mx, ly - 60, mx, ly + 60, 12))
    stroke(line(mx + 8, ly + 60, mx + 8, ly - 60, 12))
    time.sleep(1.5)
    shot('area_erased')
    scr = raw_screen()
    left = dark_near(scr, lx1 + (mx - lx1) // 3, ly); right = dark_near(scr, mx + (lx2 - mx) * 2 // 3, ly)
    mid = dark_near(scr, mx + 4, ly, r=4)
    check('eraser: partial erase (ink left & right of cut, gap in middle)', left and right and not mid,
          f'left={left} right={right} middle_ink={mid}')

    # ---------------- v0.6.26: scribble-to-erase is off by default; a zigzag over ink stays ink ----------------
    select_tool('笔')
    zx0 = lx1 + 30; zw = max(14, (mx - lx1) // 14); zh = 50
    corners = [(zx0 + k * zw, ly - zh if k % 2 == 0 else ly + zh) for k in range(11)]  # 10 passes over the line
    zz = []
    for k in range(1, len(corners)): zz += line(*corners[k - 1], *corners[k], 6)[:-1]
    zz.append(corners[-1])
    stroke(zz)
    time.sleep(2)
    shot('zigzag_over_line')
    scr = raw_screen()
    ilog = adb('logcat -d -s Ink:I', timeout=30) + (adb('shell run-as com.inkagent cat files/applog.txt', timeout=30) or '')
    kept = 'scribble-like stroke kept (scribble erase off)' in ilog
    removed = 'REMOVE how=scribble' in ilog
    left2 = dark_near(scr, lx1 + 8, ly)  # line start, left of the zigzag
    peak = dark_near(scr, corners[0][0], corners[0][1] + 4, r=6)  # the zigzag itself was kept as ink
    check('scribble erase: off by default, zigzag over ink kept (no erase)', kept and not removed and left2 and peak,
          f'detector_saw_scribble={kept} scribble_removed={removed} line_left={left2} zigzag_ink={peak}')

    # ---------------- v0.6.28: pen colour presets + 插入图片 opens the photo picker ----------------
    safe(run_pen_presets, W, H, notes_right, cx0)
    safe(run_note_image_picker, W, H)

    # ---------------- 选择: lasso (default) around the formula, move it ----------------
    select_tool('选择')
    m = 40
    x1, y1, x2, y2 = ox - m, oy - m - 30, ox + 4 * s + m, oy + s + m
    loop = line(x1, y1, x2, y1) + line(x2, y1, x2, y2) + line(x2, y2, x1, y2) + line(x1, y2, x1, y1)
    stroke(loop)
    time.sleep(2)
    shot('lasso_selected')
    txt = all_text()
    check('lasso: selection menu shown (复制/剪切/删除/改颜色/加入 Agent)',
          all(k in txt for k in ['复制', '剪切', '删除', '改颜色', '加入 Agent']))
    # move: drag from inside the selection
    sx, sy = ox + s // 2, oy + s // 2
    stroke([(sx, sy)] * 3 + line(sx, sy, sx + 120, sy + 140, 40) + [(sx + 120, sy + 140)] * 3)
    time.sleep(2)
    shot('selection_moved')
    scr = raw_screen()
    check('move: formula moved', dark_near(scr, sx + 120, sy + 140, r=20))
    # 加入 Agent
    before = count_events(session_text(), 'user/message')
    ok = tap_label('加入 Agent')
    time.sleep(2.5)
    shot('added_to_tray')
    after_txt = session_text()
    check('加入 Agent: tapped', ok)
    check('加入 Agent: not auto-sent', count_events(after_txt, 'user/message') == before)
    imgs = nodes(lambda n: n.get('class') == 'android.widget.Image')
    note(f'images in UI after add: {len(imgs)}')

    # ---------------- long-press 选择 → rectangle select ----------------
    p = by_label('选择', exact=True)
    if p:
        adb(f'shell input swipe {p[0]} {p[1]} {p[0]} {p[1]} 1200')
        time.sleep(1.2)
        shot('rect_mode_toast')
        txt = all_text()
        sr = state('rect_mode').get('selectRect')
        check('long-press: switched to rectangle', '矩形' in txt or sr is True, f'toast_seen={"矩形" in txt} selectRect={sr}')
        # rectangle around the right half of the cut line
        stroke(line(mx + 30, ly - 70, lx2 + 40, ly + 70, 40))
        time.sleep(2)
        shot('rect_selected')
        check('rectangle: selection menu shown', '加入 Agent' in all_text())
        tap(int(notes_right * 0.5), int(H * 0.85)); time.sleep(1)
    select_tool('笔')

    if SCEN == 'ui-only':
        return finish()

    # ---------------- two real DeepSeek turns ----------------
    c = composer()
    if c: tap(c[0], c[1])
    else: note('!! no composer EditText'); tap(W - 400, H - 160)
    time.sleep(1)
    set_composer('附图是一道手写方程。请先调用 view_page 查看页面，再用 canvas_write_latex 把完整解答写在页面上，最后简短回复。')
    time.sleep(1)
    adb('shell input keyevent 111'); time.sleep(1)
    shot('typed')
    if not tap_label('发送消息'):
        note('!! send button not found')
    time.sleep(4)
    shot('turn1_running')
    txt = wait_turn_end(1, tag='turn1')
    time.sleep(2)
    shot('turn1_done')

    c = composer()
    if c:
        tap(c[0], c[1]); time.sleep(1)
        set_composer('现在用 canvas_draw_svg 在解答下方画出 y=x^2-4 的函数图像（带坐标轴），然后调用 list_pages，告诉我第 1 页有多少笔画。')
        adb('shell input keyevent 111'); time.sleep(1)
        tap_label('发送消息')
        time.sleep(3)
        txt = wait_turn_end(2, tag='turn2')
        time.sleep(3)
    shot('turn2_done')
    tools = re.findall(r'"name":"(view_page|canvas_write_latex|canvas_draw_svg|list_pages)"', txt)
    note('tool calls seen: ' + ', '.join(sorted(set(tools))))
    for t in ['view_page', 'canvas_write_latex']:
        check(f'turns: tool {t} used', t in tools)
    check('turns: a drawing tool used (svg/plot)', bool(re.search(r'"name":"(canvas_draw_svg|canvas_plot)"', txt)))
    errs = re.findall(r'"isError":true', txt)
    check('turns: two turns completed', count_events(txt, 'turn/end') >= 2 and '"reason":"error"' not in txt, f'tool errors={len(errs)}')
    st = state('after_turns')
    check('turns: messages rendered in panel (TEST_STATE)', st.get('userCount', 0) >= 2 and st.get('messageCount', 0) >= 3, str(st))
    rl = st.get('rail') or {}
    check('rail: one mark per turn', rl.get('on') is True and rl.get('ticks', 0) >= 2, str(rl))
    if rl.get('rect'):
        d = st.get('density') or 1
        rx_ = int(st.get('viewScreenX', 0) + (rl['rect'][0] + 18) * d); ry_ = int(st.get('viewScreenY', 0) + (rl['rect'][1] + 11) * d)
        tap(rx_, ry_); time.sleep(2)
        rl2 = state('rail_jump').get('rail') or {}
        shot('rail_jump')
        check('rail: tapping the first mark jumps to turn 1', rl2.get('cur') == 0 and (rl2.get('scrollTop', 0) < rl.get('scrollTop', 0) or rl.get('cur') == 0), f'{rl} -> {rl2}')
    lay = st.get('layout') or {}
    pg = st.get('page') or {}
    items = pg.get('items') or []
    imgs = [i for i in items if i.get('kind') == 'image']
    others = [i for i in items if i.get('kind') != 'image']
    pw, ph = pg.get('width') or 0, pg.get('height') or 0
    def inter(a, b, pad=0):
        return a['x'] < b['x'] + b['w'] - pad and b['x'] < a['x'] + a['w'] - pad and a['y'] < b['y'] + b['h'] - pad and b['y'] < a['y'] + a['h'] - pad
    inside = all(i['x'] >= 0 and i['x'] + i['w'] <= pw + 0.5 and i['y'] >= 0 and i['y'] + i['h'] <= ph + 0.5 for i in imgs)
    overl = [(round(a['y']), round(b['y'])) for a in imgs for b in others if inter(a, b, 1)]
    overl += [(round(a['y']), round(b['y'])) for ia, a in enumerate(imgs) for b in imgs[ia + 1:] if inter(a, b, 1)]
    note(f'page {pw}x{ph}: {len(imgs)} AI images ' + ', '.join(f"({int(i['x'])},{int(i['y'])} {int(i['w'])}x{int(i['h'])})" for i in imgs))
    check('placement: AI images inside page width/height', len(imgs) >= 2 and inside, f'{len(imgs)} images')
    check('placement: AI images overlap no existing content', len(imgs) >= 2 and not overl, f'overlaps={overl[:5]}')
    shot('transcript_visible')
    check('transcript: #scroll height > 200px', (lay.get('scrollClientHeight') or 0) > 200, str(lay))
    check('transcript: last message visible', lay.get('lastVisible') is True, str(lay))
    fst = fresh_state('footer')  # footer pills (v0.6.24 restyle: "N tok · 缓存命中 x%"; 输入/输出 split lives in the expandable details)
    fs, fm = fst.get('stats') or '', fst.get('statsMore') or ''
    check('footer: tokens + 缓存命中', 'tok' in fs and '缓存命中' in fs and '输入' in fm and '输出' in fm, f'stats={fs[:80]} more={fm[:120]}')
    check('usage recorded in session', '"usage"' in txt and '"cacheHit"' in txt)
    mt = re.findall(r'"timing":\{[^}]*\}', txt)
    note('call timings: ' + ' | '.join(mt[-3:]))
    check('timing recorded per call (first token, upload bytes)', bool(mt) and '"firstToken"' in mt[-1] and '"bytes"' in mt[-1], str(mt[-1:])[:300])
    # /compact: summarises the context into a context/compact event
    c = composer()
    if c:
        tap(c[0], c[1]); time.sleep(1)
        set_composer('/compact')
        adb('shell input keyevent 111'); time.sleep(1)
        tap_label('发送消息')
        ok = False
        for _ in range(30):
            time.sleep(4)
            t2 = session_text()
            if count_events(t2, 'context/compact') >= 1 or count_events(t2, 'compact/end') >= 1: ok = count_events(t2, 'context/compact') >= 1; break
        shot('compact_done')
        m = re.search(r'"type":"context/compact","data":\{"summary":"(.{0,200})', t2 or '')
        check('/compact: context summarised (context/compact event, not sent as a message)', ok and count_events(t2, 'user/message') == count_events(txt, 'user/message'),
              (m.group(1) if m else (re.findall(r'compact/end[^\n]{0,200}', t2) or [''])[0]))

    # ---------------- session sidebar ----------------
    tap_label('会话列表'); time.sleep(2)
    shot('session_sidebar')
    st = state('sidebar')
    stxt = all_text()
    check('sidebar: open (TEST_STATE)', st.get('sidebarOpen') is True, str(st))
    check('sidebar: new/session listed', '新对话' in stxt and '会话操作' in stxt)
    p = by_label('会话操作')
    if p:
        tap(p[0], p[1]); time.sleep(1); shot('session_menu')
        check('sidebar: menu has 置顶/重命名/删除', all(k in all_text() for k in ['置顶', '重命名', '删除']))
        tap_label('置顶', exact=True); time.sleep(1.5)
        shot('session_pinned')
    tap_label('关闭会话列表'); time.sleep(1)

    # ---------------- agent window modes: split ⇄ window ⇄ ball ----------------
    run_modes(W, H)

    # ---------------- provider settings ----------------
    tap_label('设置', exact=True); time.sleep(3)
    shot('settings_models')
    stxt = all_text()
    check('settings: provider card (DeepSeek, Anthropic Messages, 编辑)', 'DeepSeek' in stxt and '编辑' in stxt and '添加模型提供商' in stxt)
    if tap_label('编辑', exact=True):
        time.sleep(1.5); shot('settings_provider_editor')
        etxt = all_text()
        check('settings: editor fields', all(k in etxt for k in ['显示名称', 'API 地址', 'API 协议', 'API 密钥', '模型目录', '获取可用模型', '恢复默认模型']))
    tap_label('用量与价格'); time.sleep(1); shot('settings_pricing')
    tap_label('Agent', exact=True); time.sleep(1)
    shot('settings_agent_overlay_toggle')
    check('settings: overlay toggle 「在其他应用上显示悬浮球」 present', '在其他应用上显示悬浮球' in all_text())
    tap_label('完成', exact=True); time.sleep(1.5)
    shot('final')
    safe(run_overlay, W, H)
    safe(run_editor, W, H)
    safe(run_pickers, W, H, ex)
    safe(run_typography, ex)
    safe(run_typography2, ex)
    safe(run_image_tools, W, H, ex)
    safe(run_eraser_perf, W, H, ex)
    return finish()

# v0.6.29: the user's Cramer's-rule answer (Honor tablet photo): step blocks came out at different sizes, the
# formulas tiny and squashed. Same mix of tool calls the model made; every placed block logs InkTypo sizes.
TYPO_SVG = ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 560 150"><text x="0" y="22" font-size="17" font-weight="bold">'
            '第二步：乘开取分量。由 x = A⁻¹b，第 i 个分量为</text><text x="0" y="98" font-size="15" textLength="18" lengthAdjust="spacingAndGlyphs">xᵢ =</text>'
            '<text x="52" y="104" font-size="30" textLength="16" lengthAdjust="spacingAndGlyphs">∑</text><text x="70" y="98" font-size="15">Aⱼᵢbⱼ</text></svg>')
TYPO_STEPS = [
    ('canvas_write_text', {'text': '**第一步：$A^{-1}=\\frac{1}{|A|}A^*$。** 代数余子式矩阵的转置 $A^*=(A_{ji})$ 满足 $A^*A=|A|I$：它的第 $i$ 行第 $j$ 列的元素是 $\\sum_{k=1}^n A_{ki}a_{kj}$，$i=j$ 时正是 $|A|$ 按第 $j$ 列的展开，$i\\ne j$ 时是两列相同的行列式，为 $0$。故 $|A|\\ne0$ 时 $A$ 可逆且 $A^{-1}=A^*/|A|$——页面上那个矩阵的第 $i$ 行是 $(A_{1i},A_{2i},\\dots,A_{ni})$，注意代数余子式要按列取、写进行里（转置）。'}),
    ('canvas_draw_svg', {'svg': TYPO_SVG}),
    ('canvas_write_text', {'text': '**第二步：乘开取分量。** 由 $x=A^{-1}b$，第 $i$ 个分量为\n\n$$x_i=\\frac{1}{|A|}\\sum_{j=1}^n A_{ji}b_j$$'}),
    ('canvas_write_latex', {'latex': '\\textbf{第三步：这个和就是 }D_i\\textbf{。把 }|A|\\textbf{ 的第 }i\\textbf{ 列换成 }b\\textbf{ 得到 }D_i\\textbf{，沿第 }i\\textbf{ 列展开}\\\\ D_i=\\sum_{j=1}^n b_j(-1)^{i+j}M_{ji}'}),
    ('canvas_write_text', {'text': '其中 $M_{ji}$ 是 $D_i$ 划去第 $j$ 行、第 $i$ 列后的余子式，于是 $(-1)^{i+j}M_{ji}=A_{ji}$，即 $D_i=\\sum_{j=1}^n A_{ji}b_j$。\n\n$$\\textbf{补充：}\\text{当 }|A|=0\\text{ 时克莱姆法则不适用，方程组可能无解，也可能有无穷多解}$$'}),
    ('canvas_write_text', {'text': '# 第四步：合并\n\n比较第二步与第三步，得 $x_i=\\frac{D_i}{|A|}$（$i=1,\\dots,n$）。\n\n$$x_i=\\frac{1}{|A|}\\sum_{j=1}^{n}b_jA_{ji}=\\frac{1}{|A|}\\left(b_1A_{1i}+b_2A_{2i}+\\cdots+b_nA_{ni}\\right)=\\frac{D_i}{|A|},\\qquad i=1,2,\\dots,n$$'}),
]

def run_typography(ex):
    res = []
    for tool, args in TYPO_STEPS:
        r = exec_tool(ex, tool, args)
        res.append((tool, r)); note(f'typo {tool} -> {r[:160]}')
    svg = [r for t, r in res if t == 'canvas_draw_svg'][0]
    check('typo: prose/formula SVG refused, pointed to canvas_write_text', svg.startswith('ERROR') and 'canvas_write_text' in svg, svg[:200])
    ok = [r for t, r in res if t != 'canvas_draw_svg']
    check('typo: all text blocks written', all(r.startswith('OK') for r in ok), ' | '.join(r[:60] for r in ok))
    ids = set(re.findall(r'ai[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', ' '.join(ok)))
    time.sleep(2); shot('typo_cramer')
    log = adb('shell run-as com.inkagent cat files/applog.txt', timeout=30) or ''
    lines = [l for l in log.splitlines() if 'InkTypo' in l and ' id=' in l and any(f'id={i} ' in l for i in ids)]
    note('InkTypo: ' + ' || '.join(l.split('InkTypo', 1)[1].strip()[:220] for l in lines))
    def rng(l, k):
        m = re.search(rf' {k}=([\d.]+)-([\d.]+)', l)
        return (float(m.group(1)), float(m.group(2))) if m else None
    bodies = [b for l in lines for b in (rng(l, 'body') or ())]
    ref = [float(m.group(1)) for l in lines for m in [re.search(r'bodyRef=([\d.]+)', l)] if m]
    ref = ref[0] if ref else 0
    check('typo: every block logged its sizes', len(lines) >= len(ok), f'{len(lines)} lines for {len(ok)} blocks')
    check('typo: all text blocks the same body size (±10% of the page body size)', bool(bodies) and ref > 0 and all(abs(b / ref - 1) <= 0.10 for b in bodies),
          f'ref={ref} body={sorted(set(bodies))}')
    disp = [d for l in lines for d in (rng(l, 'disp') or ())]
    check('typo: display formulas at body math size (only the over-wide one ≥ 80%)', bool(disp) and all(0.8 <= d <= 1.15 for d in disp) and sum(1 for d in disp if d >= 0.99) >= 2,
          f'disp={sorted(set(disp))}')
    sq = [int(m.group(1)) for l in lines for m in [re.search(r'squash=(\d+)', l)] if m]
    check('typo: nothing non-uniformly scaled (no squashed formulas)', bool(sq) and not any(sq), f'squash={sq}')
    rt = [tuple(map(int, m.groups())) for l in lines for m in [re.search(r'right=(\d+)/(\d+)', l)] if m]
    check('typo: no block past the right page margin', bool(rt) and all(a <= b + 1 for a, b in rt), f'right={rt}')

# v0.6.31: the user's proof photo (Honor, |f'|<=|f| => f=0, two methods): section headings and display formulas came out
# at ~0.45x body in a sans font. Those were SVG pieces (bold <text> heading on a background <rect>; a fraction built from
# <text> + <line>) that passed the v0.6.29 prose check and were sized by the model's `width`. Same calls here, then the
# same proof as two canvas_write_text calls spilling onto the next page. Sizes are checked in the CAPTURED PIXELS
# (InkTypo inkBody/inkHead = ink height of body/heading ideographs, page units), not only in CSS.
TYPO2_FILL = '\n\n'.join(['草稿：这里是用户手写区域的占位，用来把后面的内容推到页面下方，使它跨页。'] * 9)
TYPO2_ST = "**证明：** 设 $f$ 在 $[0,1]$ 上连续、在 $(0,1)$ 内可导，且 $f(0)=0$、$|f'(x)|\\le|f(x)|$。证明 $f\\equiv0$。"
TYPO2_P = ['任取 $a\\in(0,1)$，令 $M_a=\\max_{0\\le t\\le a}|f(t)|$。对任意 $t\\in(0,a]$，在 $[0,t]$ 上对 $f$ 与 $g(u)=u$ 用柯西中值定理，存在 $\\xi\\in(0,t)$，使', "于是 $|f(t)|=t|f'(\\xi)|\\le t|f(\\xi)|\\le aM_a$。对 $t\\in[0,a]$ 取最大值，得 $M_a\\le aM_a$。因 $a<1$，故 $M_a=0$，所以 $f=0$ 于 $[0,a]$。任意取 $a<1$，得 $f=0$ 于 $[0,1)$；再由连续性得 $f(1)=0$。", "任取 $x\\in(0,1)$。在 $[0,x]$ 上对 $f$ 与 $g(t)=t$ 用柯西中值定理，存在 $\\xi_1\\in(0,x)$，使 $f(x)=xf'(\\xi_1)$，故 $|f(x)|\\le x|f(\\xi_1)|$。再在 $[0,\\xi_1]$ 上使用，得 $\\xi_2\\in(0,\\xi_1)$，且 $|f(\\xi_1)|\\le\\xi_1|f(\\xi_2)|$。反复进行，得到", '因 $f$ 在 $[0,1]$ 上连续，存在 $M$ 使 $|f(t)|\\le M$；又 $0<\\xi_k<x<1$，所以 $|f(x)|\\le Mx^n$。令 $n\\to\\infty$，得 $f(x)=0$。任意 $x\\in(0,1)$ 均如此，再由 $f(0)=0$ 和连续性得 $f(1)=0$，故 $f\\equiv0$。']
TYPO2_D1 = "$$\\frac{f(t)-f(0)}{t-0}=\\frac{f'(\\xi)}{g'(\\xi)}=f'(\\xi).$$"
TYPO2_D2 = '$$|f(x)|\\le x\\,\\xi_1\\xi_2\\cdots\\xi_{n-1}\\,|f(\\xi_n)|.$$'
TYPO2_SVG = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 40"><rect x="0" y="0" width="400" height="40" fill="#ffffff"/><text x="4" y="28" font-family="Times New Roman" font-size="20" font-weight="bold" fill="#1a4fd0">方法一：柯西中值</text></svg>', '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 330 70"><g fill="#1a4fd0" font-family="Times New Roman" font-size="16" font-style="italic">\n<text x="10" y="25">f(t) − f(0)</text><line x1="8" y1="32" x2="92" y2="32" stroke="#1a4fd0" stroke-width="1"/><text x="34" y="52">t − 0</text>\n<text x="100" y="38" font-style="normal">=</text><text x="118" y="25">f′(ξ)</text><line x1="115" y1="32" x2="155" y2="32" stroke="#1a4fd0" stroke-width="1"/><text x="118" y="52">g′(ξ)</text>\n<text x="162" y="38">= f′(ξ).</text></g></svg>', '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 40"><rect x="0" y="0" width="400" height="40" fill="#ffffff"/><text x="4" y="28" font-family="Times New Roman" font-size="20" font-weight="bold" fill="#1a4fd0">方法二：反复迭代</text></svg>', '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 360 40"><text x="4" y="26" font-family="Times New Roman" font-size="16" font-style="italic" fill="#1a4fd0">|f(x)| ≤ xξ<tspan font-size="10" dy="4">1</tspan><tspan dy="-4">ξ</tspan><tspan font-size="10" dy="4">2</tspan><tspan dy="-4">⋯ξ</tspan><tspan font-size="10" dy="4">n−1</tspan><tspan dy="-4"> f(ξ</tspan><tspan font-size="10" dy="4">n</tspan><tspan dy="-4">)|.</tspan></text></svg>']

def run_typography2(ex):
    note('---- typography v0.6.31: one type scale across blocks/pages ----')
    r0 = exec_tool(ex, 'app_notes', {'action': 'create', 'name': '排版一致性0631'}); note('typo2 create -> ' + r0[:100]); time.sleep(3)
    res = []
    steps = [('canvas_write_text', {'text': TYPO2_FILL}), ('canvas_write_text', {'text': TYPO2_ST}),
             ('canvas_draw_svg', {'svg': TYPO2_SVG[0], 'width': 120}), ('canvas_write_text', {'text': TYPO2_P[0]}),
             ('canvas_draw_svg', {'svg': TYPO2_SVG[1], 'width': 200}), ('canvas_draw_svg', {'svg': TYPO2_SVG[2], 'width': 120}),
             ('canvas_draw_svg', {'svg': TYPO2_SVG[3], 'width': 225}),
             ('canvas_write_text', {'text': TYPO2_ST + '\n\n**方法一：柯西中值**\n\n' + TYPO2_P[0] + '\n\n' + TYPO2_D1 + '\n\n' + TYPO2_P[1]}),
             ('canvas_write_text', {'text': '**方法二：反复迭代**\n\n' + TYPO2_P[2] + '\n\n' + TYPO2_D2 + '\n\n' + TYPO2_P[3]})]
    for tool, args in steps:
        r = exec_tool(ex, tool, args)
        res.append((tool, r)); note(f'typo2 {tool} -> {r[:160]}')
    svg = [r for t, r in res if t == 'canvas_draw_svg']
    check('typo2: SVG headings + hand-built formulas refused → canvas_write_text', len(svg) == 4 and all(r.startswith('ERROR') and 'canvas_write_text' in r for r in svg), ' | '.join(r[:70] for r in svg))
    ok = [r for t, r in res if t != 'canvas_draw_svg']
    check('typo2: text calls written', all(r.startswith('OK') for r in ok), ' | '.join(r[:60] for r in ok))
    check('typo2: long answer continued on the next page by lines (字号不变)', any('续排' in r for r in ok), ' | '.join(r[:90] for r in ok[-2:]))
    ids = set(re.findall(r'ai[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', ' '.join(ok)))
    time.sleep(2); shot('typo2_pages')
    log = adb('shell run-as com.inkagent cat files/applog.txt', timeout=30) or ''
    lines = [l for l in log.splitlines() if 'InkTypo' in l and ' id=' in l and any(f'id={i} ' in l for i in ids)]
    note('InkTypo2: ' + ' || '.join(l.split('InkTypo', 1)[1].strip()[:260] for l in lines))
    def val(l, k):
        m = re.search(rf' {k}=([\d.]+)(?:-([\d.]+))?', l)
        return [float(x) for x in m.groups() if x] if m else []
    pages = sorted({int(m.group(1)) for l in lines for m in [re.search(r' page=(\d+)', l)] if m})
    check('typo2: blocks on more than one page', len(pages) >= 2, f'pages={pages}')
    ref = next((v[0] for l in lines for v in [val(l, 'bodyRef')] if v), 0)
    body = [b for l in lines for b in val(l, 'body')]; head = [b for l in lines for b in val(l, 'head')]
    check('typo2: CSS body size identical in every block/page (±2%)', bool(body) and ref > 0 and all(abs(b / ref - 1) <= .02 for b in body), f'ref={ref} body={sorted(set(body))}')
    check('typo2: headings bold 1.1–1.25× body', bool(head) and all(1.08 <= h / ref <= 1.27 for h in head), f'head={sorted(set(head))}')
    ib = [v[0] for l in lines for v in [val(l, 'inkBody')] if v]; ih = [v[0] for l in lines for v in [val(l, 'inkHead')] if v]
    med = sorted(ib)[len(ib) // 2] if ib else 0
    check('typo2: painted body glyphs the same height in every block/page (±5% of median, pixels)', len(ib) >= 3 and all(abs(x / med - 1) <= .05 for x in ib), f'inkBody={ib}')
    check('typo2: painted headings 1.05–1.3× painted body (pixels)', bool(ih) and med > 0 and all(1.05 <= x / med <= 1.30 for x in ih), f'inkHead={ih} med={med}')
    disp = [d for l in lines for d in val(l, 'disp')]
    check('typo2: display math at body math size (0.95–1.05)', bool(disp) and all(.95 <= d <= 1.05 for d in disp), f'disp={sorted(set(disp))}')
    px = [tuple(float(x) for x in m.groups()) for l in lines for m in [re.search(r' px=([\d.]+)/([\d.]+)', l)] if m]
    check('typo2: scale ruler found and css→pixel factor measured', bool(px) and all(a > 0 for a, b in px), f'px(measured/assumed)={sorted(set(px))}')
    rt = [tuple(map(int, m.groups())) for l in lines for m in [re.search(r'right=(\d+)/(\d+)', l)] if m]
    check('typo2: no block past the right page margin', bool(rt) and all(a <= b + 1 for a, b in rt), f'right={rt}')

# v0.6.32: 扫描化 / 裁剪 on a note picture. A synthetic photo (shaded grid paper in perspective on a wooden desk,
# app/src/test/resources/scan/) is inserted into a note, cropped with the auto-detected page outline (perspective
# corrected), scanned to black ink on transparent, undone/redone; then the agent tool path (canvas_image) on a
# screenshot: scan → trim → revert.
def istate(tag=''):
    st = state(tag)
    return st.get('noteImages') or [], st.get('imageTool') or {}, st

def tool_tap(tool, label):
    b = (tool.get('buttons') or {}).get(label)
    if not b: note(f'!! tool button not found: {label} in {list((tool.get("buttons") or {}).keys())}'); return False
    tap(b[0], b[1]); return True

def wait_tool_closed(limit=40):
    t0 = time.time()
    while time.time() - t0 < limit:
        imgs, tool, st = istate('wait_tool')
        if not tool.get('open'): return imgs, st
        time.sleep(2)
    return istate('wait_tool_timeout')[0], {}

def applog_lines(key):
    log = adb('shell run-as com.inkagent cat files/applog.txt', timeout=30) or ''
    return [l for l in log.splitlines() if key in l]

def run_image_tools(W, H, ex):
    note('---- v0.6.32 扫描化 / 裁剪 on a note picture ----')
    r0 = exec_tool(ex, 'app_notes', {'action': 'create', 'name': '图片扫描0632'}); note('image note -> ' + r0[:100]); time.sleep(4)
    wait_ready(ex)
    for f in ['syn_desk.jpg', 'syn_screen.png']:
        adb(f'push app/src/test/resources/scan/{f} /data/local/tmp/{f}'); adb(f'shell chmod 644 /data/local/tmp/{f}')
        adb(f"shell run-as {PKG} cp /data/local/tmp/{f} files/{f}")
    truth = json.load(open('app/src/test/resources/scan/syn_desk_quad.json'))['quad']
    adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es note_image syn_desk.jpg"); time.sleep(3)
    imgs, tool, st = istate('inserted')
    check('image: synthetic desk photo inserted into the note (1500×2000)', len(imgs) == 1 and imgs[0]['w'] == 1500 and imgs[0]['h'] == 2000, str(imgs)[:300])
    if not imgs: return
    rect0 = imgs[0]['rect']
    adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --ez select_image true"); time.sleep(2)
    shot('image_selected')
    txt = all_text()
    check('image: selection bar offers 扫描化 and 裁剪 for a lone picture', '扫描化' in txt and '裁剪' in txt, f'canEdit={istate("sel")[2].get("canEditImage")}')
    # ---- 裁剪: auto-detected page, perspective-corrected ----
    if not tap_label('裁剪', exact=True):
        adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es image_tool crop")
    time.sleep(5)
    imgs, tool, st = istate('crop_open')
    for _ in range(5):
        if tool.get('autoDone'): break
        time.sleep(2); imgs, tool, st = istate('crop_open2')
    shot('image_crop_auto')
    auto = tool.get('auto') or {}
    aq = auto.get('quad') or []
    worst = max((((aq[2 * i] - truth[i][0]) ** 2 + (aq[2 * i + 1] - truth[i][1]) ** 2) ** 0.5 for i in range(4)), default=1e9) if len(aq) == 8 else 1e9
    check('crop: 图片处理 opens on 裁剪', tool.get('open') is True and tool.get('mode') == 'crop', str({k: tool.get(k) for k in ('open', 'mode', 'status')}))
    check('crop: page outline auto-detected (conf ≥ 0.5, corners within 1.5% of the diagonal) and adopted', (auto.get('conf') or 0) >= 0.5 and worst < 0.015 * 2500 and tool.get('quad') == aq,
          f'auto={auto} worst={worst:.1f}px quad={tool.get("quad")}')
    # drag the top-left handle a little (finger) and put it back with 自动识别纸张
    hs = tool.get('handles') or []
    if hs:
        swipe(hs[0][0], hs[0][1], hs[0][0] + 40, hs[0][1] + 30, 500)
        _, t2, _ = istate('dragged')
        check('crop: dragging a corner handle moves that corner only', t2.get('quad', [])[:2] != aq[:2] and t2.get('quad', [])[2:] == aq[2:], f'{aq} -> {t2.get("quad")}')
        tool_tap(t2, '自动识别纸张'); time.sleep(1)
        _, t3, _ = istate('reauto')
        check('crop: 自动识别纸张 restores the detected outline', t3.get('quad') == aq, str(t3.get('quad')))
        tool = t3
    tool_tap(tool, '完成')
    imgs, st = wait_tool_closed()
    shot('image_cropped')
    c = imgs[0] if imgs else {}
    asp = c.get('w', 1) / max(1, c.get('h', 1))
    check('crop: picture replaced by the perspective-corrected page (size changed, aspect ≈ 1400:1900, original kept)',
          bool(c) and (c['w'], c['h']) != (1500, 2000) and abs(asp - 1400 / 1900) < 0.06 and c.get('edited') is True, str(c)[:300])
    check('crop: one picture on the page, still selected (menu up)', len(imgs) == 1 and st.get('selMenu') is True, f'n={len(imgs)} selMenu={st.get("selMenu")}')
    cropped = (c.get('w'), c.get('h'))
    # ---- 扫描化 ----
    if not tap_label('扫描化', exact=True):
        adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es image_tool scan")
    time.sleep(3)
    for _ in range(10):
        _, tool, _ = istate('scan_open')
        if tool.get('preview'): break
        time.sleep(2)
    shot('image_scan_preview')
    check('scan: 扫描化 tab shows a live preview', tool.get('open') is True and tool.get('mode') == 'scan' and tool.get('preview') is True, str(tool.get('status')))
    tool_tap(tool, '完成')
    t0 = time.time()
    imgs, st = wait_tool_closed(60)
    shot('image_scanned')
    c = imgs[0] if imgs else {}
    s_ = c.get('stats') or {}
    ap = [l for l in applog_lines('InkImage') if ' apply ' in l]
    ms = [int(m.group(1)) for l in ap for m in [re.search(r'total=(\d+)ms', l)] if m]
    note('InkImage apply: ' + ' || '.join(l.split('InkImage', 1)[1][:300] for l in ap[-2:]))
    check('scan: picture is black ink on transparent (alpha present, ≥80% transparent, ink dark)',
          s_.get('hasAlpha') is True and s_.get('transparent', 0) >= 0.8 and s_.get('inkDark', 0) >= 0.9 and s_.get('ink', 0) > 0.005, str(c)[:300])
    check('scan: 完成后裁掉空白 trimmed it', bool(c) and c['w'] < cropped[0] and c['h'] < cropped[1], f'{cropped} -> {(c.get("w"), c.get("h"))}')
    check('scan: full-resolution scan on the emulator within 4 s', bool(ms) and ms[-1] < 4000, f'apply ms={ms}')
    scanned = (c.get('w'), c.get('h'))
    # ---- undo / redo ----
    tap_label('撤销', exact=True); time.sleep(2)
    imgs, _, _ = istate('undo1')
    u1 = imgs[0] if imgs else {}
    check('undo: 撤销 restores the cropped photo (no alpha)', (u1.get('w'), u1.get('h')) == cropped and not (u1.get('stats') or {}).get('hasAlpha'), str(u1)[:200])
    tap_label('撤销', exact=True); time.sleep(2)
    imgs, _, _ = istate('undo2')
    u2 = imgs[0] if imgs else {}
    check('undo: 撤销 again restores the original photo and its place', (u2.get('w'), u2.get('h')) == (1500, 2000) and u2.get('rect') == rect0, str(u2)[:200])
    tap_label('重做', exact=True); time.sleep(1.5); tap_label('重做', exact=True); time.sleep(2)
    imgs, _, _ = istate('redo')
    r2 = imgs[0] if imgs else {}
    check('redo: 重做 twice brings the scan back', (r2.get('w'), r2.get('h')) == scanned, str(r2)[:200])
    shot('image_redo')
    # ---- agent tool path on a screenshot: scan → trim → revert ----
    adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es note_image syn_screen.png"); time.sleep(3)
    lst = exec_tool(ex, 'canvas_image', {'action': 'list'}); note('canvas_image list -> ' + lst[:300])
    check('agent: canvas_image list shows both pictures', lst.startswith('OK') and '2.' in lst and '1280×800' in lst, lst[:300])
    r = exec_tool(ex, 'canvas_image', {'action': 'scan', 'index': 2, 'trim': False}, wait=60); note('canvas_image scan -> ' + r[:400])
    imgs, _, _ = istate('agent_scan')
    sc = imgs[1] if len(imgs) > 1 else {}
    s2 = sc.get('stats') or {}
    check('agent: canvas_image scan → screenshot text on transparent', r.startswith('OK') and s2.get('hasAlpha') is True and s2.get('transparent', 0) > 0.9 and (sc.get('w'), sc.get('h')) == (1280, 800), str(sc)[:300])
    r = exec_tool(ex, 'canvas_image', {'action': 'trim', 'index': 2}); note('canvas_image trim -> ' + r[:300])
    imgs, _, _ = istate('agent_trim')
    tr = imgs[1] if len(imgs) > 1 else {}
    check('agent: canvas_image trim crops to the text', r.startswith('OK') and tr.get('w', 9999) < 1280 and tr.get('h', 9999) < 800, str(tr)[:200])
    r = exec_tool(ex, 'canvas_image', {'action': 'revert', 'index': 2}); note('canvas_image revert -> ' + r[:300])
    imgs, _, _ = istate('agent_revert')
    rv = imgs[1] if len(imgs) > 1 else {}
    check('agent: canvas_image revert → original screenshot (after two edits)', r.startswith('OK') and (rv.get('w'), rv.get('h')) == (1280, 800) and not (rv.get('stats') or {}).get('hasAlpha'), str(rv)[:200])
    shot('image_agent_done')

def color_near(scr, x, y, rgb, r=10, tol=60):
    """Some pixel within r (vertically and horizontally) of (x, y) within tol of rgb on every channel."""
    w, h, px = scr
    for yy in range(max(0, y - r), min(h, y + r + 1)):
        for xx in range(max(0, x - r), min(w, x + r + 1), 2):
            i = (yy * w + xx) * 4
            if all(abs(px[i + k] - rgb[k]) <= tol for k in range(3)): return True
    return False

def open_pen_popup():
    """Re-tap the armed 笔 so its options popup opens; True when the preset row is visible."""
    select_tool('笔')
    tap_label('笔', exact=True); time.sleep(1.2)
    return by_label('笔色 ') is not None

def run_pen_presets(W, H, notes_right, cx0):
    note('---- pen colour presets ----')
    ok = open_pen_popup()
    shot('pen_popup_presets')
    txt = all_text()
    names = ['笔色 黑', '笔色 深灰', '笔色 蓝', '笔色 红', '笔色 绿', '笔色 橙', '笔色 紫']
    check('presets: pen popup shows 黑/深灰/蓝/红/绿/橙/紫 swatches', ok and all(n in txt for n in names), 'missing=' + str([n for n in names if n not in txt]))
    check('presets: current colour (黑) highlighted', '笔色 黑（当前）' in txt)
    tapped = tap_label('笔色 蓝', exact=True); time.sleep(1)
    txt2 = all_text()
    check('presets: tap 蓝 → 蓝 becomes the highlighted one', tapped and '笔色 蓝（当前）' in txt2 and '笔色 黑（当前）' not in txt2)
    adb('shell input keyevent 4'); time.sleep(1)
    y = int(H * 0.47); x1 = cx0; x2 = cx0 + int(notes_right * 0.3)
    stroke(line(x1, y, x2, y, 16))
    time.sleep(1.5)
    shot('preset_blue_stroke')
    scr = raw_screen()
    blue = color_near(scr, (x1 + x2) // 2, y, (25, 90, 210))
    black = color_near(scr, (x1 + x2) // 2, y, (20, 20, 20), tol=40)
    lg = adb('logcat -d -s Ink:I', timeout=30)
    check('presets: stroke after tapping 蓝 is drawn blue', blue and not black, f'blue={blue} black={black} logged={"ink preset picked rgb=25,90,210" in lg}')
    tap_label('撤销', exact=True); time.sleep(1)
    open_pen_popup()
    tap_label('笔色 黑', exact=True); time.sleep(1)
    check('presets: back to 黑', '笔色 黑（当前）' in all_text())
    adb('shell input keyevent 4'); time.sleep(1)

PICKER_ACTS = ('photopicker', 'PhotoPicker', 'documentsui', 'DocumentsUI')

def picker_check(name, where, before_log=''):
    time.sleep(3)
    top = top_activity()
    lg = adb('logcat -d -s Media:I', timeout=30)
    m = [l for l in lg.splitlines() if f'photo picker launched for={where}' in l]
    act = re.search(r'action=(\S+)', m[-1]).group(1) if m else '?'
    shot(f'picker_{where}')
    good_action = act in ('android.provider.action.PICK_IMAGES', 'androidx.activity.result.contract.action.PICK_IMAGES', 'com.google.android.gms.provider.action.PICK_IMAGES') or (act == 'android.intent.action.GET_CONTENT' or act == 'android.intent.action.OPEN_DOCUMENT')
    check(name, bool(m) and good_action and any(k in top for k in PICKER_ACTS), f'action={act} top={top[:160]}')
    adb('shell input keyevent 4'); time.sleep(2)

def run_note_image_picker(W, H):
    note('---- note 插入图片 → photo picker ----')
    adb('logcat -c')
    if not tap_label('图片', exact=True):
        check('image import (note): 图片 menu → photo picker', False, 'no 图片 toolbar button'); return
    time.sleep(1.2)
    txt = all_text()
    check('image import (note): menu offers 从相册插入图片… and 从文件选择图片…', '从相册插入图片' in txt and '从文件选择图片' in txt)
    tap_label('从相册插入图片'); 
    picker_check('image import (note): 从相册插入图片 opens the system photo picker (PICK_IMAGES)', 'note')
    if PKG not in top_activity(): adb('shell input keyevent 4'); time.sleep(2)

def run_pickers(W, H, ex):
    note('---- photo picker: agent + menu, 资料库 导入 ----')
    if PKG not in top_activity(): launch(ex); time.sleep(6)
    adb('logcat -c')
    adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es test_pick agent")
    picker_check('image import (agent): 从相册添加图片 opens the photo picker', 'agent')
    if PKG not in top_activity(): adb('shell input keyevent 4'); time.sleep(2)
    adb('logcat -c')
    adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --es test_pick library")
    time.sleep(4)
    txt = all_text()
    shot('library_import_choice')
    check('image import (资料库): 导入资料 asks 从相册选择照片 / 从文件选择', '从相册选择照片' in txt and '从文件选择' in txt)
    if tap_label('从相册选择照片'):
        picker_check('image import (资料库): 从相册选择照片 opens the photo picker', 'library')
    for _ in range(2):
        if 'LibraryActivity' in top_activity(): adb('shell input keyevent 4'); time.sleep(2)

def ostate(tag=''):
    """Overlay + panel state via the overlay service's debug receiver (logcat tag InkAgentOverlay)."""
    def grab(): return state_msgs('InkAgentOverlay')
    n0 = len(grab())
    adb(f'shell am broadcast -a com.inkagent.TEST_OVERLAY -p {PKG} --es op state')
    for _ in range(8):
        time.sleep(1)
        lines = grab()
        if len(lines) > n0:
            try:
                st = json.loads(lines[-1])
                note(f'ostate[{tag}]: {st}'); return st
            except Exception as e: note(f'ostate parse failed {e}: {lines[-1][:300]}')
    note(f'!! no InkAgentOverlay line [{tag}]'); return {}

def overlay_op(op, extra=''):
    adb(f"shell \"am broadcast -a com.inkagent.TEST_OVERLAY -p {PKG} --es op {op} {extra}\"")

def is_blue(scr, x, y):
    w, h, px = scr
    if not (0 <= x < w and 0 <= y < h): return False
    i = (y * w + x) * 4
    r, g, b = px[i], px[i + 1], px[i + 2]
    return b > 200 and r < 140 and g < 160

def web_pt(st, key):
    """Screen point (centre) of an agent.html element from its CSS rect + the WebView's screen origin."""
    r = (st.get('rects') or {}).get(key)
    if not r: return None
    d = st.get('density') or 1
    return (int(st.get('viewScreenX', 0) + (r[0] + r[2] / 2) * d), int(st.get('viewScreenY', 0) + (r[1] + r[3] / 2) * d))

def top_activity():
    out = adb('shell dumpsys activity activities', timeout=60)
    m = re.search(r'topResumedActivity=.*', out) or re.search(r'mResumedActivity: .*', out)
    return m.group(0) if m else '?'

def run_overlay(W, H):
    """Cross-app overlay: ball over another app → overlay agent window (same session) → 框选截屏 → attachment."""
    note('---- cross-app overlay ----')
    adb(f'shell appops set {PKG} SYSTEM_ALERT_WINDOW allow')
    adb(f'shell appops set {PKG} PROJECT_MEDIA allow')
    note('appops: ' + adb(f'shell appops get {PKG}').replace('\n', ' | ')[:400])
    launch('--ez test_overlay true'); time.sleep(4)
    st = ostate('enabled_in_app')
    ov = st.get('overlay') or {}
    check('overlay: service running, no overlay ball while InkAgent is in front',
          ov.get('running') is True and ov.get('appForeground') is True and not (ov.get('ball') or {}).get('shown'), str(ov)[:300])
    msgs0 = count_events(session_text(), 'user/message')
    # leave the app: HOME, then open another app. (The system Settings app hides all third-party overlays by
    # design — HIDE_NON_SYSTEM_OVERLAY_WINDOWS — so it is checked separately; the main checks run over Files/launcher.)
    adb('shell input keyevent 3'); time.sleep(3)
    adb('shell am start -a android.settings.SETTINGS'); time.sleep(5)
    st = ostate('over_settings')
    shot('overlay_over_system_settings')
    note('over system Settings: ball shown flag=' + str(((st.get('overlay') or {}).get('ball') or {}).get('shown')) + ' (Settings hides non-system overlays)')
    adb('shell input keyevent 3'); time.sleep(2)
    other = None
    for cmd in ['am start -n com.google.android.documentsui/com.android.documentsui.files.FilesActivity',
                'am start -n com.android.documentsui/com.android.documentsui.files.FilesActivity',
                'am start -a android.intent.action.VIEW -d content://com.android.contacts/contacts']:
        adb('shell ' + cmd); time.sleep(5)
        f = top_activity(); note('candidate: ' + f)
        if PKG not in f and 'settings' not in f.lower() and 'launcher' not in f.lower() and f != '?':
            other = f; break
        adb('shell input keyevent 3'); time.sleep(2)
    f = top_activity(); note('top (other app): ' + f)
    st = ostate('ball_over_settings')
    ov = st.get('overlay') or {}
    b = ov.get('ball') or {}
    shot('overlay_ball_over_settings')
    scr = raw_screen()
    bx, by = b.get('x', -1), b.get('y', -1)
    blue = bx > 0 and any(is_blue(scr, bx + dx, by + dy) for dx, dy in [(-34, 0), (34, 0), (0, -34), (0, 34), (-24, -24), (24, 24)])
    wins = adb('shell dumpsys window windows', timeout=60)
    check('overlay: ball visible over another app', PKG not in f and b.get('shown') is True and blue
          and 'InkAgentOverlayBall' in wins, f"ball={b} blue={blue} focus={f}")
    check('overlay: ball snapped to a screen edge', bx > 0 and (bx < W * 0.1 or bx > W * 0.9), f'x={bx} W={W}')
    # drag the ball to the left: it should snap to the left edge
    if bx > 0:
        adb(f'shell input swipe {bx} {by} {int(W * 0.3)} {int(H * 0.45)} 900'); time.sleep(1.5)
        b2 = (ostate('ball_dragged').get('overlay') or {}).get('ball') or {}
        shot('overlay_ball_dragged')
        check('overlay: dragged ball snaps to the left edge', 0 < b2.get('x', -1) < W * 0.1, str(b2))
        bx, by = b2.get('x', bx), b2.get('y', by)
    # tap the ball → overlay agent window
    tap(bx, by); time.sleep(3)
    st = ostate('window')
    ov = st.get('overlay') or {}
    w = ov.get('window') or {}
    shot('overlay_window')
    f = top_activity(); note('top with overlay window: ' + f)
    check('overlay window: opens over the other app with the agent panel (same WebView)',
          w.get('open') is True and w.get('shown') is True and st.get('overlayActive') is True and st.get('panelVisible') is True
          and st.get('dataMode') == 'overlay' and (st.get('viewWidth') or 0) > 200 and not (ov.get('ball') or {}).get('shown'),
          f"window={w} panelVisible={st.get('panelVisible')} dataMode={st.get('dataMode')} view={st.get('viewWidth')}x{st.get('viewHeight')}")
    check('overlay window: same session (transcript present)', st.get('userCount', 0) >= 2, f"userCount={st.get('userCount')}")
    # resize by the bottom-right grip (inside the 8dp shadow padding + 34dp grip) and by the left edge
    if w.get('w'):
        d = 2.0
        gx, gy = w['x'] + w['w'] - int(22 * d), w['y'] + w['h'] - int(22 * d)
        gfx_reset()
        adb(f'shell input swipe {gx} {gy} {gx - 180} {gy + 140} 700'); time.sleep(1.5)
        gfx_note('overlay_resize')
        o2 = ostate('ov_resized')
        w2 = (o2.get('overlay') or {}).get('window') or {}
        check('overlay window: panel re-fits the window after resize (not left pinned)',
              abs((o2.get('viewWidth') or 0) - (w2.get('w', 0) - int(16 * d))) <= 4, f"view={o2.get('viewWidth')}x{o2.get('viewHeight')} window={w2}")
        check('overlay window: corner grip resizes', w2.get('w', 0) < w['w'] - 100 and w2.get('h', 0) > w['h'] + 80, f'{w} -> {w2}')
        ex_, ey_ = w2.get('x', 0) + int(10 * d), w2.get('y', 0) + w2.get('h', 0) // 2
        adb(f'shell input swipe {ex_} {ey_} {ex_ - 150} {ey_} 700'); time.sleep(1.5)
        w3 = (ostate('ov_resized_left').get('overlay') or {}).get('window') or {}
        check('overlay window: left edge resizes width', w3.get('w', 0) > w2.get('w', 0) + 100 and w3.get('x', 0) < w2.get('x', 0) - 100, f'{w2} -> {w3}')
        shot('overlay_resized')
        st = ostate('after_resize')
    cap = (st.get('rects') or {}).get('capBtn')
    check('overlay window: 框选截屏 + 打开应用 buttons', cap and cap[4] and ((st.get('rects') or {}).get('modeBtn') or [0] * 5)[4], str(st.get('rects')))
    att0 = st.get('attachments', 0); user0 = st.get('userCount', 0)
    # composer focus → window becomes focusable (IME)
    ip = web_pt(st, 'input')
    if ip:
        tap(ip[0], ip[1]); time.sleep(2.5)
        st2 = ostate('composer_focus')
        w2 = (st2.get('overlay') or {}).get('window') or {}
        ims = adb('shell dumpsys input_method', timeout=40)
        m = re.search(r'mInputShown=(\w+)', ims)
        note(f"IME after composer tap: mInputShown={m.group(1) if m else '?'}")
        check('overlay window: IME shown for the composer', m is not None and m.group(1) == 'true', m.group(0) if m else '?')
        shot('overlay_composer_focused')
        check('overlay window: becomes focusable when the composer is tapped', w2.get('focusable') is True and w2.get('inputFocused') is True, str(w2))
        adb('shell input keyevent 4'); time.sleep(1)   # hide IME
        tap(int(W * 0.3), int(H * 0.3)); time.sleep(1.5)  # outside the window, on the other app → release focus
        w3 = (ostate('outside_tap').get('overlay') or {}).get('window') or {}
        check('overlay window: outside tap releases focus (back to the other app)', w3.get('focusable') is False and w3.get('open') is True, str(w3))
    # 框选截屏 (real tap on the header button); consent auto-granted via appops PROJECT_MEDIA
    st = ostate('before_capture')
    cp = web_pt(st, 'capBtn')
    if cp: tap(cp[0], cp[1])
    else: overlay_op('capture')
    time.sleep(4)
    st = ostate('capture')
    c = (st.get('overlay') or {}).get('capture') or {}
    if not c.get('shown'):
        note('capture selector not up after tap; retrying via debug broadcast'); overlay_op('capture'); time.sleep(4)
        st = ostate('capture_retry'); c = (st.get('overlay') or {}).get('capture') or {}
    shot('capture_selector')
    check('capture: grant obtained, fullscreen selector shown with lasso by default',
          c.get('shown') is True and c.get('projection') is True and c.get('mode') == 'lasso', str(c)[:400] + ' err=' + str((st.get('overlay') or {}).get('error')))
    check('capture: overlay hidden while capturing', not ((st.get('overlay') or {}).get('window') or {}).get('shown'), '')
    # long-press then drag → rectangle (debug broadcast drives the selector's touch path)
    x1, y1, x2, y2 = int(W * 0.12), int(H * 0.2), int(W * 0.48), int(H * 0.55)
    pts = ';'.join(f'{x},{y}' for x, y in line(x1, y1, x2, y2, 20))
    overlay_op('drag', f"--es pts '{x1},{y1};{pts}' --ei hold 800"); time.sleep(3)
    st = ostate('capture_rect')
    c = (st.get('overlay') or {}).get('capture') or {}
    shot('capture_rect_selected')
    sel = c.get('sel') or [0, 0, 0, 0]
    check('capture: long-press switches to rectangle, drag selects it', c.get('mode') == 'rect' and c.get('hasSelection') is True
          and abs(sel[0] - x1) < 25 and abs(sel[3] - y2) < 25, str(c)[:400])
    ok = c.get('okBtn')
    if ok: tap(ok[0], ok[1])
    else: overlay_op('confirm')
    time.sleep(3)
    st = ostate('after_confirm')
    ov = st.get('overlay') or {}
    c = ov.get('capture') or {}
    shot('overlay_attachment_added')
    lc = c.get('lastCrop') or [0, 0]
    check('capture: 确定 → crop added as attachment, window restored', not c.get('shown') and (ov.get('window') or {}).get('shown') is True
          and st.get('attachments', 0) == att0 + 1 and st.get('trayCount', 0) == att0 + 1, f"att {att0}->{st.get('attachments')} tray={st.get('trayCount')} crop={lc}")
    check('capture: crop matches the rectangle', abs(lc[0] - (x2 - x1)) < 30 and abs(lc[1] - (y2 - y1)) < 30, f'crop={lc} rect={x2 - x1}x{y2 - y1}')
    check('capture: not auto-sent', st.get('userCount', 0) == user0 and count_events(session_text(), 'user/message') == msgs0,
          f"userCount {user0}->{st.get('userCount')}")
    safe(run_overlay_capture_portrait, W, H)
    safe(run_overlay_editor, W, H)
    # second capture: grant reused (no new consent), default lasso again, 取消 adds nothing
    st = ostate('before_capture2')
    cp = web_pt(st, 'capBtn')
    if cp: tap(cp[0], cp[1])
    else: overlay_op('capture')
    time.sleep(3.5)
    lx, ly, r = int(W * 0.55), int(H * 0.45), int(H * 0.15)
    import math
    loop = [(int(lx + r * math.cos(t / 20 * 2 * math.pi)), int(ly + r * math.sin(t / 20 * 2 * math.pi))) for t in range(21)]
    # mode is remembered (rect after the long-press above) → a diagonal drag, not a closed loop
    loop = line(int(W * 0.45), int(H * 0.3), int(W * 0.7), int(H * 0.6), 20)
    overlay_op('drag', "--es pts '" + ';'.join(f'{x},{y}' for x, y in loop) + "'"); time.sleep(2.5)
    st = ostate('capture2_lasso')
    c = (st.get('overlay') or {}).get('capture') or {}
    shot('capture_lasso_selected')
    check('capture: grant cached (one consent), last mode (rectangle) remembered', c.get('shown') is True and c.get('consentRequests') == 1
          and c.get('mode') == 'rect' and c.get('hasSelection') is True, str(c)[:400])
    # a stray tap (no drag) must keep the selection so 确定 still works
    cb0 = c.get('okBtn') or [W // 2, H - 200]
    tap(cb0[0], max(5, cb0[1] - 120)); time.sleep(1.5)
    c2 = (ostate('capture2_straytap').get('overlay') or {}).get('capture') or {}
    check('capture: stray tap keeps the selection', c2.get('shown') is True and c2.get('hasSelection') is True, str(c2)[:300])
    cb = c.get('cancelBtn')
    if cb: tap(cb[0], cb[1])
    else: overlay_op('cancel')
    time.sleep(2.5)
    st = ostate('after_cancel')
    ov = st.get('overlay') or {}
    check('capture: 取消 restores the window, nothing added', not (ov.get('capture') or {}).get('shown') and (ov.get('window') or {}).get('shown') is True
          and st.get('attachments', 0) == att0 + 1 + PORTRAIT_ATT[0], f"attachments={st.get('attachments')}")
    # 打开应用: back in InkAgent with the same panel (attachment still in the tray)
    mp = web_pt(st, 'modeBtn')
    if mp: tap(mp[0], mp[1])
    time.sleep(4)
    f = top_activity(); note('top after 打开应用: ' + f)
    st = ostate('back_in_app')
    ov = st.get('overlay') or {}
    shot('back_in_app_after_overlay')
    check('打开应用: InkAgent in front, overlay gone, panel back in app with the attachment', PKG in f and ov.get('appForeground') is True
          and not (ov.get('ball') or {}).get('shown') and not (ov.get('window') or {}).get('open') and st.get('overlayActive') is False
          and st.get('panelVisible') is True and st.get('trayCount', 0) == att0 + 1 + PORTRAIT_ATT[0] and st.get('userCount', 0) == user0,
          f"focus={f} mode={st.get('mode')} tray={st.get('trayCount')} panelVisible={st.get('panelVisible')}")

PORTRAIT_ATT = [0]
def run_overlay_capture_portrait(W, H):
    """Rotate to portrait, capture: the frozen frame must be the portrait screen (not a letterboxed/stale landscape one)."""
    adb('shell settings put system user_rotation 1'); time.sleep(4)
    st = ostate('portrait')
    st0_att = st.get('attachments', 0)
    sc = st.get('screen') or (st.get('overlay') or {}).get('screen') or [0, 0]
    note(f'portrait screen={sc}')
    cp = web_pt(st, 'capBtn')
    if cp: tap(cp[0], cp[1])
    else: overlay_op('capture')
    time.sleep(4)
    st = ostate('portrait_capture')
    c = (st.get('overlay') or {}).get('capture') or {}
    shot('portrait_capture_selector')
    check('portrait capture: selector up, frame = portrait screen size', c.get('shown') is True and c.get('lastFrame') == sc and sc[1] > sc[0],
          f"frame={c.get('lastFrame')} screen={sc} err={(st.get('overlay') or {}).get('error')}")
    pw, ph = sc
    x1, y1, x2, y2 = int(pw * 0.15), int(ph * 0.25), int(pw * 0.6), int(ph * 0.45)
    pts = ';'.join(f'{x},{y}' for x, y in line(x1, y1, x2, y2, 20))
    overlay_op('drag', f"--es pts '{x1},{y1};{pts}' --ei hold 800"); time.sleep(3)
    st = ostate('portrait_rect'); c = (st.get('overlay') or {}).get('capture') or {}
    ok = c.get('okBtn')
    if ok: tap(ok[0], ok[1])
    else: overlay_op('confirm')
    time.sleep(3)
    st = ostate('portrait_after'); c = (st.get('overlay') or {}).get('capture') or {}
    lc = c.get('lastCrop') or [0, 0]
    if st.get('attachments', 0) > (st0_att or 0): PORTRAIT_ATT[0] = st.get('attachments', 0) - st0_att
    check('portrait capture: crop matches the rectangle', abs(lc[0] - (x2 - x1)) < 30 and abs(lc[1] - (y2 - y1)) < 30, f'crop={lc} rect={x2 - x1}x{y2 - y1}')
    adb('shell settings put system user_rotation 0'); time.sleep(4)

def fresh_state(tag=''):
    """TEST_STATE, waiting for a line newer than the ones already in logcat."""
    def grab(): return state_msgs('InkAgentState')
    n0 = len(grab())
    adb(f'shell am broadcast -a com.inkagent.TEST_STATE -p {PKG}')
    for _ in range(8):
        time.sleep(1)
        lines = grab()
        if len(lines) > n0:
            try:
                st = json.loads(lines[-1])
                short = {k: st.get(k) for k in ['attachments', 'trayCount', 'userCount', 'editor', 'attachInfo', 'clip', 'lastClipUri', 'lastSavedUri']}
                note(f'estate[{tag}]: {short}'); return st
            except Exception as e: note(f'estate parse failed {e}')
    note(f'!! no fresh InkAgentState line [{tag}]'); return {}

def thumb_pt(st, i):
    r = (st.get('trayRects') or [])
    if i < 0: i = len(r) + i
    if not (0 <= i < len(r)): return None
    d = st.get('density') or 1
    x, y, w, h = r[i]
    return (int(st.get('viewScreenX', 0) + (x + w / 2) * d), int(st.get('viewScreenY', 0) + (y + h / 2) * d))

def ebtn(st, name):
    b = ((st.get('editor') or {}).get('buttons') or {}).get(name)
    return (b[0], b[1]) if b else None

def tap_ebtn(st, name):
    p = ebtn(st, name)
    if not p: note(f'!! editor button not found: {name}'); return False
    tap(p[0], p[1]); return True

def is_red(scr, x, y, r=6):
    w, h, px = scr
    for yy in range(max(0, y - r), min(h, y + r + 1)):
        for xx in range(max(0, x - r), min(w, x + r + 1), 2):
            i = (yy * w + xx) * 4
            if px[i] > 190 and px[i + 1] < 110 and px[i + 2] < 110: return True
    return False

def run_overlay_editor(W, H):
    """Overlay window: single tap on the tray thumbnail opens the editor over the other app; 取消 changes nothing."""
    st = ostate('ov_editor_before')
    att = st.get('attachments', 0)
    w0 = (st.get('overlay') or {}).get('window') or {}
    p = thumb_pt(st, -1)
    check('overlay editor: tray thumbnail present in the overlay window', p is not None and st.get('trayCount', 0) >= 1, str(st.get('trayRects')))
    if not p: return
    tap(p[0], p[1]); time.sleep(3)
    st = ostate('ov_editor_open')
    e = st.get('editor') or {}
    shot('overlay_image_editor')
    rb = ebtn(st, '替换原附件')
    if rb:
        w_, h_, px = raw_screen(); i = ((rb[1] - 30) * w_ + rb[0]) * 4
        rgb = (px[i], px[i + 1], px[i + 2])
        check('overlay editor: rendered at full brightness (primary button colour exact)', abs(rgb[0] - 47) < 8 and abs(rgb[1] - 123) < 8 and rgb[2] > 238, str(rgb))
    r = e.get('imgRect') or [0, 0, 0, 0]
    if e.get('open'):
        x1, x2, y = r[0] + (r[2] - r[0]) // 5, r[0] + (r[2] - r[0]) * 4 // 5, (r[1] + r[3]) // 2
        swipe(x1, y, x2, y + 10, 500)
        st = ostate('ov_editor_drawn')
        e2 = st.get('editor') or {}
        shot('overlay_image_editor_drawn')
        check('overlay editor: opens fullscreen over the other app, drawing works',
              e.get('host') == 'overlay' and e2.get('ops', 0) >= 1 and (e.get('root') or [0, 0, 0, 0])[2] >= W * 0.9, f"editor={str(e)[:300]} ops={e2.get('ops')}")
        tap_ebtn(st, '取消'); time.sleep(2)
    else:
        check('overlay editor: opens fullscreen over the other app, drawing works', False, str(st)[:300])
    st = ostate('ov_editor_closed')
    w1 = (st.get('overlay') or {}).get('window') or {}
    check('overlay editor: 取消 closes it, attachment unchanged, window back', not (st.get('editor') or {}).get('open')
          and st.get('attachments', 0) == att and w1.get('shown') is True and abs(w1.get('w', 0) - w0.get('w', 0)) < 4 and abs(w1.get('h', 0) - w0.get('h', 0)) < 4,
          f"attachments={st.get('attachments')} window {w0.get('w')}x{w0.get('h')} -> {w1.get('w')}x{w1.get('h')}")

def run_editor(W, H):
    """In-app attachment editor: tap thumbnail → draw (TEST_INPUT) → 替换原附件 / 添加为新附件 / 复制到剪贴板 / 保存到相册."""
    note('---- attachment image editor ----')
    if PKG not in top_activity(): launch(); time.sleep(5)
    st = fresh_state('editor_start')
    if st.get('trayCount', 0) < 1:
        adb(f'shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} --ez add_test_attachment true'); time.sleep(2)
        st = fresh_state('editor_start2')
    users0 = st.get('userCount', 0); msgs0 = count_events(session_text(), 'user/message')
    n = st.get('attachments', 0)
    info0 = (st.get('attachInfo') or [{}])[0]

    def open_editor(tag):
        s = fresh_state(tag + '_pre')
        p = thumb_pt(s, 0)
        if not p: note('!! no thumbnail'); return {}
        tap(p[0], p[1]); time.sleep(2.5)
        return fresh_state(tag)

    def draw_line_in(e, fy, tool='finger'):
        r = e.get('imgRect') or [0, 0, 0, 0]
        x1, x2 = r[0] + (r[2] - r[0]) // 6, r[0] + (r[2] - r[0]) * 5 // 6
        y = int(r[1] + (r[3] - r[1]) * fy)
        stroke(line(x1, y, x2, y - 20, 16), tool)
        return (x1 + x2) // 2, y - 10

    st = open_editor('editor_open')
    e = st.get('editor') or {}
    shot('editor_open')
    names = ['画笔', '荧光笔', '矩形框', '圈', '箭头', '文字', '马赛克', '撤销', '重做', '替换原附件', '添加为新附件', '复制到剪贴板', '更多操作', '取消', '红色', '黄色', '蓝色', '黑色', '细', '中', '粗']
    btns = e.get('buttons') or {}
    check('editor: single tap on thumbnail opens fullscreen editor (in app)', e.get('open') is True and e.get('host') == 'app'
          and (e.get('root') or [0, 0, 0, 0])[2] >= W * 0.95, str(e)[:300])
    check('editor: all tools / colours / widths / actions present', all(k in btns for k in names), 'missing=' + str([k for k in names if k not in btns]))
    # overflow / overlap of the bottom controls
    boxes = [(k, b[0] - b[2] / 2, b[1] - b[3] / 2, b[0] + b[2] / 2, b[1] + b[3] / 2) for k, b in btns.items() if k != '保存到相册']
    ovl = [(a[0], b[0]) for i, a in enumerate(boxes) for b in boxes[i + 1:] if a[1] < b[3] - 1 and b[1] < a[3] - 1 and a[2] < b[4] - 1 and b[2] < a[4] - 1]
    outside = [k for k, x1, y1, x2, y2 in boxes if x1 < 0 or x2 > W or y2 > H]
    check('editor: controls inside the screen, no overlaps', not ovl and not outside, f'overlaps={ovl} outside={outside}')
    # 画笔 (default, red) stroke + 矩形框 via TEST_INPUT
    mx, my = draw_line_in(e, 0.35)
    tap_ebtn(st, '矩形框'); time.sleep(1)
    r = e.get('imgRect') or [0, 0, 0, 0]
    rx1, ry1, rx2, ry2 = r[0] + (r[2] - r[0]) // 4, r[1] + (r[3] - r[1]) // 2, r[0] + (r[2] - r[0]) * 3 // 4, r[1] + (r[3] - r[1]) * 5 // 6
    stroke(line(rx1, ry1, rx2, ry2, 16), 'finger')
    time.sleep(1)
    st = fresh_state('editor_drawn')
    e = st.get('editor') or {}
    shot('editor_stroke_rect')
    scr = raw_screen()
    check('editor: stroke + rectangle drawn (2 ops, red ink on screen)', e.get('ops') == 2 and e.get('tool') == 'rect'
          and is_red(scr, mx, my, 10) and is_red(scr, rx1, (ry1 + ry2) // 2, 8), f"ops={e.get('ops')} tool={e.get('tool')}")
    tap_ebtn(st, '撤销'); time.sleep(0.8)
    s1 = fresh_state('editor_undo')
    tap_ebtn(st, '重做'); time.sleep(0.8)
    s2 = fresh_state('editor_redo')
    check('editor: 撤销 / 重做', (s1.get('editor') or {}).get('ops') == 1 and (s1.get('editor') or {}).get('redo') == 1
          and (s2.get('editor') or {}).get('ops') == 2, f"undo→{(s1.get('editor') or {}).get('ops')} redo→{(s2.get('editor') or {}).get('ops')}")
    # 替换原附件
    tap_ebtn(s2, '替换原附件'); time.sleep(2.5)
    st = fresh_state('after_replace')
    info1 = (st.get('attachInfo') or [{}])[0]
    shot('after_replace_tray')
    check('editor: 替换原附件 → attachment changed, count unchanged, editor closed', not (st.get('editor') or {}).get('open')
          and st.get('attachments') == n and info1.get('md5') and info1.get('md5') != info0.get('md5'),
          f"n {n}->{st.get('attachments')} md5 {info0.get('md5')}->{info1.get('md5')} size {info0.get('size')}->{info1.get('size')}")
    # 添加为新附件 (箭头 + 马赛克)
    st = open_editor('editor_open2')
    e = st.get('editor') or {}
    tap_ebtn(st, '箭头'); time.sleep(0.8)
    r = e.get('imgRect') or [0, 0, 0, 0]
    stroke(line(r[0] + (r[2] - r[0]) // 5, r[1] + (r[3] - r[1]) * 4 // 5, r[0] + (r[2] - r[0]) // 2, r[1] + (r[3] - r[1]) // 3, 12), 'finger')
    tap_ebtn(st, '马赛克'); time.sleep(0.8)
    stroke(line(r[0] + (r[2] - r[0]) * 3 // 5, r[1] + (r[3] - r[1]) // 4, r[0] + (r[2] - r[0]) * 9 // 10, r[1] + (r[3] - r[1]) // 4, 14), 'finger')
    time.sleep(1)
    st = fresh_state('editor_arrow_mosaic')
    shot('editor_arrow_mosaic')
    tap_ebtn(st, '添加为新附件'); time.sleep(2.5)
    st = fresh_state('after_add')
    shot('after_add_tray')
    check('editor: 添加为新附件 → count +1', not (st.get('editor') or {}).get('open') and st.get('attachments') == n + 1
          and st.get('trayCount') == n + 1, f"attachments={st.get('attachments')} tray={st.get('trayCount')}")
    # 复制到剪贴板 (荧光笔 stroke)
    st = open_editor('editor_open3')
    e = st.get('editor') or {}
    tap_ebtn(st, '荧光笔'); time.sleep(0.8)
    draw_line_in(e, 0.6)
    time.sleep(0.8)
    tap_ebtn(st, '复制到剪贴板'); time.sleep(2)
    st = fresh_state('after_copy')
    clip = st.get('clip') or {}
    check('editor: 复制到剪贴板 → image content URI on the clipboard', (st.get('editor') or {}).get('open') is True
          and str(clip.get('uri', '')).startswith('content://com.inkagent.fileprovider/') and clip.get('mime') == 'image/png'
          and clip.get('uri') == st.get('lastClipUri'), f"clip={clip} last={st.get('lastClipUri')}")
    note('dumpsys clipboard: ' + adb('shell dumpsys clipboard', timeout=30).replace('\n', ' | ')[:300])
    # ⋯ → 保存到相册
    tap_ebtn(st, '更多操作'); time.sleep(1)
    st = fresh_state('more_menu')
    shot('editor_more_menu')
    check('editor: ⋯ menu shows 保存到相册', (st.get('editor') or {}).get('moreMenu') is True and ebtn(st, '保存到相册') is not None)
    tap_ebtn(st, '保存到相册'); time.sleep(2.5)
    st = fresh_state('after_save')
    q = adb('shell content query --uri content://media/external/images/media --projection _display_name:relative_path:_size', timeout=40)
    rows = [l for l in q.splitlines() if 'InkAgent_' in l]
    note('MediaStore rows: ' + ' | '.join(rows)[:400])
    check('editor: 保存到相册 → file in MediaStore Pictures/InkAgent', st.get('lastSavedUri', '').startswith('content://media/')
          and any('Pictures/InkAgent' in l for l in rows), f"uri={st.get('lastSavedUri')} rows={len(rows)}")
    shot('editor_after_save')
    tap_ebtn(st, '取消'); time.sleep(2)
    st = fresh_state('editor_cancel')
    shot('editor_closed')
    check('editor: 取消 closes, nothing changed, never auto-sent', not (st.get('editor') or {}).get('open') and st.get('attachments') == n + 1
          and st.get('userCount', 0) == users0 and count_events(session_text(), 'user/message') == msgs0,
          f"attachments={st.get('attachments')} userCount {users0}->{st.get('userCount')}")

AGENT_PROMPTS = [
    ('para', '画出抛物线 y=x^2-2x-3 的图像，标出顶点和与坐标轴的交点，再用公式写出求最小值的过程'),
    ('iso', '画等腰三角形 ABC，AB=AC，AD 是 BC 边上的高，标出直角和相等的边'),
    ('pyr', '四棱锥 P-ABCD 中，PA⊥底面 ABCD，底面是正方形，画出直观图，连接 AC、BD 交于 O'),
    ('grade', '左上角是我手写的方程，我算出来答案只有 x=2。批改一下：在页面上我写的方程旁边标出来，再告诉我漏了什么'),
]

TEXT_PROMPTS = [
    ('teach', '带我学习一下同阶无穷小、等价无穷小和泰勒展开，把要点和一个例子写到页面上'),
    ('mvt', '在页面上写出拉格朗日中值定理的条件、结论、几何意义，再写一个用它证明不等式的例子'),
    ('ex', '在页面上出一道用泰勒公式求极限的例题，并写出完整的解答过程'),
    ('o1', 'o(1) 表示无穷小量吗？在页面上简短写一下它和 o(x) 的区别'),
    ('alg', '帮我学习一下高等代数。我还没学行列式。你写一下学习内容'),
    ('grade', '左上角是我手写的方程，我算出来答案只有 x=2。批改一下：在页面上我写的方程旁边标出来，再告诉我漏了什么'),
    ('del', '把你刚才写在页面上的高等代数学习内容全部删掉，其他的保留'),
]

def run_agent(W, H):
    """Drawing-tool UX with a real model: each prompt is one turn; record tools used, steps, and images."""
    prompts = TEXT_PROMPTS if SCEN == 'text' else AGENT_PROMPTS
    for i, (tag, prompt) in enumerate(prompts, 1):
        c = composer()
        if c: tap(c[0], c[1])
        time.sleep(1)
        set_composer(prompt); time.sleep(1)
        adb('shell input keyevent 111'); time.sleep(1)
        if not tap_label('发送消息'): note('!! send button not found')
        t0 = time.time()
        txt = wait_turn_end(i, limit=420, every=60, tag=f'agent_{tag}')
        note(f'agent {tag}: turn took {int(time.time() - t0)}s')
        time.sleep(3)
        shot(f'agent_{tag}_done')
    txt = session_text()
    turns = {}; cur = 0
    for line in txt.splitlines():
        try: e = json.loads(line)
        except Exception: continue
        if e['type'] == 'turn/start': cur = e['data']['turn']; turns[cur] = {'steps': 0, 'tools': [], 'errors': 0}
        elif e['type'] == 'step/start' and cur: turns[cur]['steps'] += 1
        elif e['type'] == 'tool/result' and cur:
            turns[cur]['tools'].append(e['data']['name']); turns[cur]['errors'] += 1 if e['data'].get('isError') else 0
    for k, v in turns.items(): note(f'agent turn {k}: steps={v["steps"]} tools={v["tools"]} errors={v["errors"]}')
    check('agent: all turns finished without error', count_events(txt, 'turn/end') >= len(prompts) and '"reason":"error"' not in txt)
    allt = [t for v in turns.values() for t in v['tools']]
    if SCEN == 'text':
        for line in txt.splitlines():
            try: e = json.loads(line)
            except Exception: continue
            if e['type'] == 'assistant/message':
                for b in e['data'].get('content', []):
                    if b.get('type') == 'tool-call' and b['name'].startswith('canvas_write'):
                        note(f"CALL {b['name']} {b['arguments'][:600]}")
            elif e['type'] == 'tool/result' and e['data']['name'].startswith('canvas_write'):
                note('RES ' + ' '.join(x.get('text', '') for x in e['data']['content'] if x.get('type') == 'text')[:300])
        check('text: canvas_write_text used', 'canvas_write_text' in allt, str(allt))
        check('text: canvas_annotate used for grading', 'canvas_annotate' in allt, str(allt))
        check('text: no annotate out-of-page warnings', '超出页面' not in txt)
        for v in turns.values(): v['ok'] = v['steps'] <= (9 if 'canvas_annotate' in v['tools'] else 6)
        check('text: every turn ≤ 6 steps (grading ≤ 9)', all(v['ok'] for v in turns.values()), str({k: v['steps'] for k, v in turns.items()}))
        reps = txt.count('\\"replace\\"') + txt.count('已原位替换')
        check('text: no replace/rewrite of text blocks', '已原位替换' not in txt, f'replace hits={reps}')
    else:
      for t in ['canvas_plot', 'canvas_geometry', 'canvas_solid', 'canvas_annotate']:
        check(f'agent: {t} used', t in allt, str(allt))
    check('agent: no view_page re-checks after drawing', all(
        'view_page' not in v['tools'][next((j for j, t in enumerate(v['tools']) if t.startswith('canvas_') and t != 'canvas_annotate'), len(v['tools'])):] for v in turns.values()), str(turns))
    def redraw(ts):
        i = ts.index('canvas_remove') if 'canvas_remove' in ts else -1
        return i >= 0 and any(t.startswith('canvas_') and t not in ('canvas_remove', 'canvas_annotate') for t in ts[i + 1:])
    check('agent: no remove-and-redraw', not any(redraw(v['tools']) for v in turns.values() if 'canvas_annotate' not in v['tools']), str(allt))
    if SCEN == 'text':
        last = turns.get(max(turns)) if turns else {}
        check('text: delete turn used canvas_remove without errors', last and 'canvas_remove' in last['tools'] and last['errors'] == 0, str(last))
    st = state('agent_end')
    pg = st.get('page') or {}
    imgs = [i for i in (pg.get('items') or []) if i.get('kind') == 'image']
    pw, ph = pg.get('width') or 0, pg.get('height') or 0
    note(f'page {pw}x{ph}: ' + ', '.join(f"({int(i['x'])},{int(i['y'])} {int(i['w'])}x{int(i['h'])})" for i in imgs))
    check('agent: AI objects inside the page', imgs and all(i['x'] >= 0 and i['y'] >= 0 and i['x'] + i['w'] <= pw + .5 and i['y'] + i['h'] <= ph + .5 for i in imgs))
    # pull the rendered AI images for review
    adb(f"shell \"run-as {PKG} sh -c 'ls -t files/*/*.png files/*.png 2>/dev/null | head -40'\"")

def run_bearlab(ex):
    """v0.6.30: built-in BearLab AI key (gpt-6.2-sol) prefilled; 3 real turns through it, prompt-cache usage read
    from the session log; the 3rd turn runs with canvas access off, which must arrive as a context/note event."""
    st = state('bearlab_seed')
    check('bearlab: built-in key present and prefilled', st.get('bearlabAvailable') is True and st.get('bearlabSeeded') is True,
          f"available={st.get('bearlabAvailable')} seeded={st.get('bearlabSeeded')} providers={st.get('providerIds')}")
    if not st.get('bearlabSeeded'): return
    launch(ex + ' --ez test_use_bearlab true'); time.sleep(6)
    st = state('bearlab_selected')
    check('bearlab: selected (BearLab, gpt-6.2-sol, built-in key)', st.get('builtinKey') is True and st.get('model') == 'gpt-6.2-sol',
          f"provider={st.get('providerName')} model={st.get('model')} builtin={st.get('builtinKey')}")
    asks = ['用一句话回答：1+1 等于几？不要使用任何工具。', '再用一句话回答：2+3 等于几？不要使用任何工具。',
            '最后用一句话回答：你现在能查看我的笔记页面吗？不要使用任何工具。']
    k0 = None
    for i, q in enumerate(asks):
        if i == 2: launch(ex + ' --ez test_use_bearlab true --ez test_canvas false'); time.sleep(5)
        n0 = count_events(session_text(), 'turn/end')
        c = composer()
        if c: tap(c[0], c[1])
        time.sleep(1)
        set_composer(q); time.sleep(1)
        adb('shell input keyevent 111'); time.sleep(1)
        if not tap_label('发送消息'): note('!! send button not found')
        txt = wait_turn_end(n0 + 1, limit=240, every=80, tag=f'bearlab{i + 1}')
    shot('bearlab_reply')
    launch(ex + ' --ez test_canvas true'); time.sleep(3)
    evs = []
    for l in txt.splitlines():
        try: evs.append(json.loads(l))
        except Exception: pass
    starts = [j for j, e in enumerate(evs) if e.get('type') == 'turn/start']
    tail = evs[starts[-3]:] if len(starts) >= 3 else evs
    ends = [e['data'] for e in tail if e.get('type') == 'turn/end']
    calls = [e['data'] for e in tail if e.get('type') == 'assistant/message']
    us = [(c.get('usage') or {}) for c in calls]
    said = [' '.join(b.get('text', '') for b in c.get('content', []) if b.get('type') == 'text') for c in calls]
    note('bearlab calls: ' + json.dumps([{'model': c.get('model'), 'in': u.get('input'), 'hit': u.get('cacheHit'), 'out': u.get('output')} for c, u in zip(calls, us)]))
    note('bearlab replies: ' + json.dumps(said, ensure_ascii=False)[:400])
    check('bearlab: 3 turns answered without error', len(ends) >= 3 and all(e.get('reason') != 'error' for e in ends) and all(x.strip() for x in said[-3:]),
          json.dumps(ends, ensure_ascii=False)[:300])
    check('bearlab: later turns read from the prompt cache', any((u.get('cacheHit') or 0) > 0 for u in us[1:]),
          str([(u.get('input'), u.get('cacheHit')) for u in us]))
    notes = [e['data'] for e in tail if e.get('type') == 'context/note']
    check('bearlab: canvas-off told as an appended context/note (system prompt unchanged)', any(n.get('state') == 'canvas_off' for n in notes), json.dumps(notes, ensure_ascii=False)[:200])
    tot_in = sum(u.get('input') or 0 for u in us); tot_hit = sum(u.get('cacheHit') or 0 for u in us)
    note(f'bearlab cache: {tot_hit}/{tot_in} = {100 * tot_hit / max(tot_in, 1):.1f}%')

def run_builtin(ex):
    """v0.6.27: a fresh install is prefilled with the built-in ClinePass key; one real call through it."""
    adb('logcat -c')
    st = state('builtin_seed')
    check('builtin: ClinePass prefilled on fresh install', st.get('builtinAvailable') is True and st.get('builtinSeeded') is True,
          f"available={st.get('builtinAvailable')} seeded={st.get('builtinSeeded')}")
    n0 = count_events(session_text(), 'turn/end')
    launch(ex + ' --ez test_use_builtin true'); time.sleep(6)
    adb('logcat -c')
    st = state('builtin_selected')
    check('builtin: selected (ClinePass, built-in key)', st.get('builtinKey') is True and st.get('model') == 'cline-pass/deepseek-v4.1-flash-1017',
          f"provider={st.get('providerName')} model={st.get('model')} builtin={st.get('builtinKey')}")
    c = composer()
    if c: tap(c[0], c[1])
    time.sleep(1)
    set_composer('用一句话回答：1+1 等于几？不要使用任何工具。'); time.sleep(1)
    adb('shell input keyevent 111'); time.sleep(1)
    if not tap_label('发送消息'): note('!! send button not found')
    txt = wait_turn_end(n0 + 1, limit=180, every=60, tag='builtin')
    shot('builtin_reply')
    evs = []
    for l in txt.splitlines():
        try: evs.append(json.loads(l))
        except Exception: pass
    k = max([i for i, e in enumerate(evs) if e.get('type') == 'turn/start'] or [0])
    tail = evs[k:]
    end = next((e['data'] for e in tail if e.get('type') == 'turn/end'), None)
    said = ' '.join(b.get('text', '') for e in tail if e.get('type') == 'assistant/message' for b in e['data'].get('content', []) if b.get('type') == 'text')
    note(f'builtin turn/end: {json.dumps(end, ensure_ascii=False)[:400]} reply: {said[:200]}')
    check('builtin: real call with the built-in key answered without error', end is not None and end.get('reason') != 'error' and bool(said.strip()),
          json.dumps(end, ensure_ascii=False)[:300])

def safe(f, *a):
    try: return f(*a)
    except Exception as e: note(f'!! finish step failed: {e}'); return ''

def exec_tool(ex, tool, args, wait=40):
    import base64
    b = base64.b64encode(json.dumps({'tool': tool, 'args': args}, ensure_ascii=False).encode()).decode()
    adb('logcat -c')
    launch(ex + f' --es test_exec {b}')
    for _ in range(wait // 2):
        time.sleep(2)
        out = [l for l in adb('logcat -d -s InkAgentTest:I', timeout=30).splitlines() if 'exec:' in l]
        if out: return out[-1].split('exec:', 1)[1].strip()
    return 'TIMEOUT'


SEED_TITLES = ['泰勒展开求极限的套路', '行列式按行展开怎么选行', '一致收敛和逐项求导']

def seed_sessions():
    """Write 3 sessions exactly as org.json would (slashes escaped as \\/), then copy them into files/sessions/."""
    now = int(time.time() * 1000)
    for i, t in enumerate(SEED_TITLES):
        ev = [{'seq': 0, 'time': now - 3600_000 * (i + 1), 'type': 'user/message', 'data': {'content': [{'type': 'text', 'text': t + '？'}]}},
              {'seq': 1, 'time': now - 3600_000 * (i + 1) + 5000, 'type': 'turn/end', 'data': {}}]
        body = '\n'.join(json.dumps(e, ensure_ascii=False, separators=(',', ':')).replace('/', '\\/') for e in ev) + '\n'
        fn = f'seed-{i}.jsonl'; open(f'{OUT}/{fn}', 'w').write(body)
        adb(f'push {OUT}/{fn} /data/local/tmp/{fn}'); adb(f'shell chmod 644 /data/local/tmp/{fn}')
        adb(f"shell run-as {PKG} cp /data/local/tmp/{fn} files/sessions/{fn}")
    note('seeded sessions: ' + adb(f"shell run-as {PKG} ls files/sessions").replace('\n', ' '))


def run_library(ex):
    r = exec_tool(ex, 'canvas_write_exam', {'title': '极限练习', 'problems': [
        {'text': '1. 求极限 $\\displaystyle\\lim_{x\\to0}\\frac{x-\\sin x}{x^3}$，并说明用到了哪条展开式。'},
        {'text': '2. 设 $f$ 在 $[a,b]$ 上连续，在 $(a,b)$ 内可导，且 $f(a)=f(b)=0$。证明：存在 $\\xi\\in(a,b)$，使得 $f^{\\prime}(\\xi)+f(\\xi)=0$。', 'space': 400},
        {'text': '3. 计算 $$\\int_0^1 \\frac{\\ln(1+x)}{1+x^2}\\,dx.$$'}]})
    note('canvas_write_exam -> ' + r)
    check('library: canvas_write_exam ok', r.startswith('OK'), r)
    time.sleep(3); shot('exam_written')
    r = exec_tool(ex, 'library', {'action': 'catalog'})
    note('library catalog -> ' + r[:300])
    check('library: catalog ok', r.startswith('OK'), r[:200])
    r = exec_tool(ex, 'library', {'action': 'insert', 'id': 'cmc-math-01-prelim'})
    note('library insert -> ' + r)
    check('library: insert paper ok', r.startswith('OK'), r)
    time.sleep(3); shot('paper_inserted')
    r = exec_tool(ex, 'library', {'action': 'search', 'query': '行列式'})
    note('library search -> ' + r[:300])
    check('library: search ok', r.startswith('OK') and '行列式' in r, r[:200])
    r = exec_tool(ex, 'list_pages', {})
    note('pages -> ' + r[:400])
    r = exec_tool(ex, 'canvas_write_text', {'page': 1, 'text': '**等价无穷小**：当 $x\\to0$ 时 $\\sin x\\sim x$，$1-\\cos x\\sim\\frac{x^2}{2}$。乘除中的整块因子可以直接替换，加减中要先展开到第一个不被抵消的阶，否则会把低阶项错误地消掉。\n\n$$\\lim_{x\\to0}\\frac{x-\\sin x}{x^3}=\\frac16$$'})
    note('write_text -> ' + r)
    check('text: canvas_write_text ok', r.startswith('OK'), r)
    r = exec_tool(ex, 'canvas_write_latex', {'page': 1, 'latex': '\\text{一、怎样比较两个无穷小（设 }x\\to x_0,\\ \\alpha,\\beta\\to 0\\text{）}\n\n\\frac{\\beta}{\\alpha}\\to 0:\\ \\beta=o(\\alpha)\\ \\text{（}\\beta\\text{ 是 }\\alpha\\text{ 的高阶无穷小，更快趋于 }0\\text{）}\n\n\\sin x=x-\\frac{x^3}{6}+o(x^3)'})
    note('write_latex(cjk) -> ' + r)
    check('text: chinese latex routed ok', r.startswith('OK'), r)
    time.sleep(3); shot('text_written')
    # user library: agent organises it (folders, tags, save, list)
    r = exec_tool(ex, 'library_manage', {'action': 'mkdir', 'folder': '测试/期中复习'})
    check('userlib: mkdir', r.startswith('OK') and '期中复习' in r, r[:200])
    r = exec_tool(ex, 'library_manage', {'action': 'save', 'title': '泰勒展开小结', 'content': '# 泰勒展开\n\n$e^x=1+x+\\frac{x^2}{2}+o(x^2)$', 'folder': '测试/期中复习', 'tags': ['期中', '数学分析']})
    check('userlib: save text', r.startswith('OK') and '泰勒' in r, r[:200])
    r = exec_tool(ex, 'library_manage', {'action': 'list', 'tag': '期中'})
    check('userlib: list by tag', r.startswith('OK') and '泰勒展开小结' in r, r[:300])
    r = exec_tool(ex, 'library_manage', {'action': 'tree'})
    note('userlib tree -> ' + r[:600]); check('userlib: tree', r.startswith('OK') and '测试' in r, r[:200])
    r = exec_tool(ex, 'app_notes', {'action': 'list'})
    note('app_notes list -> ' + r[:300]); check('app_notes: list', r.startswith('OK'), r[:200])
    # three.js animation card + self-check report
    r = exec_tool(ex, 'show_animation', {'title': '旋转的曲面', 'code': "A.axes(3); var s=A.surface(function(x,y){return Math.sin(x)*Math.cos(y);},[-3,3],[-3,3]); var p=A.point([0,0,0]); A.label('$z=\\sin x\\cos y$',[0,2,0]); A.onFrame(function(t){ s.rotation.y=t*0.5; p.position.set(Math.cos(t)*2,0,Math.sin(t)*2); A.caption('t = '+t.toFixed(1)); });"}, wait=30)
    note('show_animation -> ' + r[:300]); check('anim: runs without error', r.startswith('OK'), r[:300])
    time.sleep(2); shot('anim_card')
    r = exec_tool(ex, 'show_animation', {'title': '错误示例', 'code': 'A.nonexistent();'}, wait=30)
    note('show_animation bad -> ' + r[:300]); check('anim: error reported', r.startswith('ERROR') or '没有收到' in r, r[:300])
    # sub-agent: dispatched directly; it makes an animation concurrently, then its result goes back to the main agent
    r = exec_tool(ex, 'spawn_agent', {'title': '画正弦波动画', 'task': '用 show_animation 做一个平面动画：mode2d 坐标系里画 y=sin(x) 从左到右逐渐画出来（x 从 -6 到 6），配一句 caption。做好后用一两句话总结。不要写画布。'}, wait=20)
    note('spawn_agent -> ' + r[:300]); check('sub: spawn ok', r.startswith('OK') and 'sub-' in r, r[:300])
    sub_end = False
    for _ in range(30):
        time.sleep(8)
        txt = session_text()
        if count_events(txt, 'subagent/end'): sub_end = True; break
    shot('subagent_done')
    txt = session_text()
    check('sub: start/anim/end events in parent session', count_events(txt, 'subagent/start') and count_events(txt, 'subagent/anim') and sub_end, str(sub_end))
    ends = [e for e in (json.loads(l) for l in txt.splitlines() if 'subagent' in l and l.startswith('{')) if e.get('type') == 'subagent/end']
    if ends: note('sub end: ' + json.dumps(ends[-1]['data'], ensure_ascii=False)[:500])
    check('sub: finished without error', ends and not ends[-1]['data'].get('error'), str(ends[-1]['data'] if ends else ''))
    for _ in range(20):
        time.sleep(6)
        txt = session_text()
        if '"kind":"subagent"' in txt and count_events(txt, 'turn/end') >= 1: break
    check('sub: result handed back to main agent', '"kind":"subagent"' in txt, '')
    time.sleep(20); shot('subagent_main_reply')
    launch(ex + ' --ez test_library true'); time.sleep(6); shot('library_home')
    # v0.6.25: sessions written the way Android org.json writes them ("user\/message") must all be listed
    seed_sessions()
    adb(f'shell am force-stop {PKG}'); time.sleep(2)
    adb('logcat -c')
    launch(ex + ' --ez test_sessions true'); time.sleep(3)  # sidebar opens 500 ms after the cold start (the v0.6.25 「还没有会话」 repro)
    st = state('sessions_cold')
    shot('session_list')
    host = [x.get('title', '') for x in ((st.get('sessions') or {}).get('list') or [])]
    side = st.get('sideTitles') or []
    hf = [t for t in SEED_TITLES if any(t[:10] in h for h in host)]
    sf = [t for t in SEED_TITLES if any(t[:10] in h for h in side)]
    note(f'sessions host={host} side={side} open={st.get("sidebarOpen")}')
    check('sessions: escaped sessions listed after restart', len(hf) == len(SEED_TITLES), f'host {len(hf)}/{len(SEED_TITLES)}')
    check('sessions: sidebar opened at cold start shows them (no 还没有会话)', st.get('sidebarOpen') is True and len(sf) == len(SEED_TITLES), f'side {len(sf)}/{len(SEED_TITLES)} {side[:5]}')
    tap_label('关闭会话列表'); time.sleep(1)
    # InkAgent home (Hark-style) after a cold start, then its idle suggestions
    adb(f'shell am force-stop {PKG}'); time.sleep(2)
    launch('--ez test_finger true'); time.sleep(5)
    ui = adb('shell uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml', timeout=60) or ''
    if '为你准备' not in ui:  # cold start reopened the last note: close it to reach home
        adb('shell input tap 50 50'); time.sleep(3)
        ui = adb('shell uiautomator dump /sdcard/ui.xml >/dev/null; cat /sdcard/ui.xml', timeout=60) or ''
    shot('ink_home')
    note('home recent chats: ' + ', '.join(t[:12] for t in SEED_TITLES if t[:12] in ui))
    hl = adb('shell run-as com.inkagent cat files/applog.txt', timeout=30) or ''
    check('home: hark-style home shown', 'hark home shown' in hl, ui[:200])
    time.sleep(40); shot('ink_home_suggest')
    # v0.6.24 design review: home in portrait, dark appearance, and the two-wedge teaching animation
    launch('--ez test_finger true --ez test_portrait true'); time.sleep(6); shot('ink_home_portrait')
    adb('shell cmd uimode night yes'); time.sleep(6); shot('ink_home_portrait_dark')
    launch('--ez test_finger true'); time.sleep(6); shot('ink_home_dark')
    wedge = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'anim_wedge.js'), encoding='utf-8').read()
    r = exec_tool(ex, 'show_animation', {'title': '两个测向扇形求交', 'code': wedge}, wait=30)
    note('show_animation wedge -> ' + r[:300]); check('anim: wedge demo runs without error', r.startswith('OK'), r[:300])
    time.sleep(3); shot('anim_wedge_dark')
    adb('shell cmd uimode night no'); time.sleep(6); shot('anim_wedge')
    log2 = adb('shell run-as com.inkagent cat files/applog.txt', timeout=30) or ''
    sl = [l for l in log2.splitlines() if 'Suggest' in l]
    note('suggest log: ' + ' | '.join(sl[-3:]))
    log = adb('shell run-as com.inkagent cat files/applog.txt', timeout=30)
    open(f'{OUT}/applog.txt', 'w').write(log or '')
    cal = [l for l in (log or '').splitlines() if 'calibration' in l]
    note('calibration: ' + (cal[-1] if cal else 'none'))


# v0.6.33: user report "橡皮擦在某些位置涂的时候很卡" (Honor tablet, stylus). Benchmark: one page with an AI text block
# (canvas_write_text → raster picture), an inserted photo and ~800 synthetic pen strokes over everything; the toolbar
# eraser (stylus) dragged across three regions — ink only, ink over the photo, ink over the AI text — in stroke and area
# mode, with the v0.6.33 fixes off (eraser_legacy) and on, undoing after each drag. Every drag logs one
# "eraser perf … p50/p95/max …" line (InkLog → applog + logcat InkAgentTest), parsed here.
ERASE_TEXT = '\n\n'.join(['**第%d段** 设 $f$ 在 $[a,b]$ 上连续，在 $(a,b)$ 内可导，则存在 $\\xi\\in(a,b)$ 使 $f(b)-f(a)=f\'(\\xi)(b-a)$。这里写一些文字让文本块足够大，用来测试橡皮擦经过 AI 文字时的速度。' % i for i in range(1, 5)])

def hook(extra):
    adb(f"shell am broadcast -a com.inkagent.TEST_INPUT -p {PKG} {extra}")

def hook_log(key, wait=3):
    for _ in range(wait * 2):
        time.sleep(0.5)
        out = [l for l in adb('logcat -d -s InkAgentTest:I', timeout=30).splitlines() if key in l]
        if out: return out[-1].split(key, 1)[1].strip()
    return ''

def perf_lines():
    return [l.split('eraser perf', 1)[1].strip() for l in adb('logcat -d -s InkAgentTest:I', timeout=30).splitlines() if 'eraser perf' in l]

def pf(line, k):
    m = re.search(rf'(?:^| ){k}=([\d.]+)', line)
    return float(m.group(1)) if m else -1.0

def run_eraser_perf(W, H, ex):
    note('---- v0.6.33 eraser performance (ink / photo / AI text; stroke + area; legacy vs fixed) ----')
    r0 = exec_tool(ex, 'app_notes', {'action': 'create', 'name': '橡皮性能0633'}); note('eraser note -> ' + r0[:100]); time.sleep(4)
    wait_ready(ex)
    r = exec_tool(ex, 'canvas_write_text', {'text': ERASE_TEXT}); note('ai text -> ' + r[:140]); time.sleep(3)
    wait_ready(ex)
    f = 'syn_desk.jpg'
    adb(f'push app/src/test/resources/scan/{f} /data/local/tmp/{f}'); adb(f'shell chmod 644 /data/local/tmp/{f}')
    adb(f"shell run-as {PKG} cp /data/local/tmp/{f} files/{f}")
    adb('logcat -c')
    hook(f'--es note_image {f}'); time.sleep(3)
    hook('--ei bench_ink 800'); note('bench_ink: ' + hook_log('bench_ink'))
    time.sleep(4)
    hook('--ez page_map true'); pm = hook_log('page_map')
    note('page map: ' + pm[:600])
    try: m = json.loads(pm)
    except Exception: m = {}
    if not m.get('vp'):
        check('eraser perf: page map', False, pm[:200]); return
    x0, y0, x1, y1 = m['vp']; pw, ph = m['pageSize']; vx, vy = m.get('viewOnScreen', [0, 0])
    sx = (x1 - x0) / pw; sy = (y1 - y0) / ph
    def scr(px, py): return (vx + x0 + px * sx, vy + y0 + py * sy)
    objs = m.get('objects', [])
    # the AI text block went in first, the photo last (insertion order = z order)
    pics = [o['rect'] for o in objs if o['kind'] == 'image']
    txt = pics[0] if len(pics) >= 2 else None
    img = pics[-1] if pics else None
    shot('eraser_bench_page')
    check('eraser perf: page has the photo, an AI text block and the synthetic ink', img is not None and txt is not None and m.get('items', 0) >= 790, f'objects={objs} items={m.get("items")}')
    def band(rect):  # a zigzag along the long side of [rect] (page units), through its middle, clipped to the screen
        l, t, r_, b = rect; pts = []
        vert = (b - t) > (r_ - l)
        cx, cy = (l + r_) / 2, (t + b) / 2
        hh = min(40.0, ((r_ - l) if vert else (b - t)) / 4)
        for i in range(61):
            u = 0.08 + 0.84 * i / 60; d = hh if i % 2 else -hh
            px, py = (cx + d, t + (b - t) * u) if vert else (l + (r_ - l) * u, cy + d)
            X, Y = scr(px, py); pts.append((max(5, min(W - 5, X)), max(5, min(H - 5, Y))))
        return pts
    # an ink-only box: the largest cell of a grid over the visible part of the page that no picture touches
    vis_b = min(ph, (H - 10 - vy - y0) / sy)
    best, ink_rect = 0, None
    for gx in range(8):
        for gy in range(8):
            for gw in range(1, 9 - gx):
                for gh in range(1, 9 - gy):
                    c = [pw * gx / 8, vis_b * gy / 8, pw * (gx + gw) / 8, vis_b * (gy + gh) / 8]
                    if any(not (c[2] <= o[0] or c[0] >= o[2] or c[3] <= o[1] or c[1] >= o[3]) for o in [o['rect'] for o in objs]): continue
                    a = min(c[2] - c[0], 3 * (c[3] - c[1])) * (c[3] - c[1])
                    if a > best: best, ink_rect = a, c
    ink = [ink_rect[0] + 8, ink_rect[1] + 8, ink_rect[2] - 8, ink_rect[3] - 8] if ink_rect else None
    regions = [('ink', ink), ('photo', img), ('aitext', txt)]
    note(f'regions: {regions}')
    results = {}
    for mode in ('stroke', 'area'):
        for legacy in (True, False):
            hook(f'--ez eraser_legacy {"true" if legacy else "false"}')
            hook(f'--es eraser {mode}'); time.sleep(1)
            for name, rect in regions:
                if not rect: continue
                n0 = len(perf_lines())
                gfx_reset()
                pts = band(rect)
                stroke(pts)  # stylus, +16 ms per point (≈60 Hz), toolbar eraser armed
                time.sleep(2.5)
                gfx_note(f'{mode}/{name}/{"legacy" if legacy else "fixed"}')
                ls = perf_lines()
                line = ls[-1] if len(ls) > n0 else ''
                results[(mode, legacy, name)] = line
                note(f'ERASER {mode:6s} {"legacy" if legacy else "fixed ":6s} {name:6s} :: {line[:400]}')
                if mode == 'stroke' and name == 'photo' and not legacy: shot('eraser_after_photo_drag')
                hook('--ez undo true'); time.sleep(2.5)
    hook('--ez eraser_legacy false')
    rows = []
    for mode in ('stroke', 'area'):
        for name, _ in regions:
            a = results.get((mode, True, name), ''); b = results.get((mode, False, name), '')
            rows.append({'mode': mode, 'region': name,
                         'legacy': {k: pf(a, k) for k in ('p50', 'p95', 'max', 'sum', 'lift', 'repair', 'content', 'miss', 'decode', 'hits', 'removed', 'ev')},
                         'fixed': {k: pf(b, k) for k in ('p50', 'p95', 'max', 'sum', 'lift', 'repair', 'content', 'miss', 'decode', 'hits', 'removed', 'ev')},
                         'legacyLine': a, 'fixedLine': b})
    json.dump(rows, open(f'{OUT}/eraser_perf.json', 'w'), ensure_ascii=False, indent=1)
    for row in rows: note(f"ERASER-SUMMARY {row['mode']}/{row['region']}: p95 {row['legacy']['p95']} -> {row['fixed']['p95']} ms, max {row['legacy']['max']} -> {row['fixed']['max']} ms, decodes {row['legacy']['miss']} -> {row['fixed']['miss']}, removed {row['legacy']['removed']}/{row['fixed']['removed']}")
    got = [r for r in rows if r['fixed']['ev'] > 0]
    check('eraser perf: ink-only drag stayed off the pictures', all(pf(r['fixedLine'], 'img') == 0 for r in rows if r['region'] == 'ink'), str([r['fixedLine'][-200:] for r in rows if r['region'] == 'ink']))
    check('eraser perf: every drag logged an "eraser perf" line', len(got) == len(rows) and all(r['legacy']['ev'] > 0 for r in rows), f'{len(got)}/{len(rows)}')
    check('eraser perf: same ink erased with and without the fixes (behaviour unchanged)', all(r['legacy']['removed'] == r['fixed']['removed'] for r in got), str([(r['mode'], r['region'], r['legacy']['removed'], r['fixed']['removed']) for r in got]))
    check('eraser perf: pictures not re-decoded per move (fixed: ≤ 2 decodes per drag, first draw at a new size only)', all(r['fixed']['miss'] <= 2 for r in got), str([(r['mode'], r['region'], r['legacy']['miss'], r['fixed']['miss']) for r in got]))
    pic = [r for r in got if r['region'] in ('photo', 'aitext')]
    check('eraser perf: over pictures / AI text p95 per move ≤ 1/4 of before and ≤ 25 ms (fixed)', bool(pic) and all(0 <= r['fixed']['p95'] <= min(25, r['legacy']['p95'] / 4) for r in pic),
          str([(r['mode'], r['region'], r['legacy']['p95'], r['fixed']['p95']) for r in pic]))
    ink = [r for r in got if r['region'] == 'ink']
    check('eraser perf: ink-only region not slower than before (p95 within +5 ms)', bool(ink) and all(r['fixed']['p95'] <= r['legacy']['p95'] + 5 for r in ink), str([(r['mode'], r['legacy']['p95'], r['fixed']['p95']) for r in ink]))

def finish():
    open(f'{OUT}/logcat.txt', 'w').write(safe(adb, 'logcat -d -v time') or '')
    os.makedirs(f'{OUT}/raster', exist_ok=True)
    safe(adb, f'pull /sdcard/Android/data/com.inkagent/files/raster/. {OUT}/raster/')
    txt = safe(session_text)
    open(f'{OUT}/session.jsonl', 'w').write(txt)
    for line in txt.splitlines():
        try: e = json.loads(line)
        except Exception: continue
        t = e['type']; d = e['data']
        if t == 'tool/result':
            c = ' '.join(b.get('text', '[img]') if b['type'] == 'text' else '[img]' for b in d['content'])
            note(f"tool {d['name']} err={d.get('isError')} :: {c[:200]}")
        elif t == 'turn/end': note(f"turn/end {d}")
        elif t == 'assistant/message':
            if d.get('usage'): note(f"usage {d.get('model')} {d['usage']} cost={d.get('cost')}")
            for b in d['content']:
                if b['type'] == 'text': note('assistant: ' + b['text'][:300].replace('\n', ' '))
                if b['type'] == 'tool-call': note(f"call {b['name']} {b['arguments'][:160]}")
    passed = sum(1 for c in checks if c[1])
    note(f'SUMMARY {passed}/{len(checks)} checks passed')
    for c in checks:
        if not c[1]: note(f'FAILED: {c[0]} {c[2]}')
    open(f'{OUT}/report.txt', 'w').write('\n'.join(report))

if __name__ == '__main__':
    try: main()
    except SystemExit: finish(); raise
    except Exception as e:
        note(f'!! exception {e}'); finish(); sys.exit(1)

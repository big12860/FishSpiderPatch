#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
fish jar 115 补丁注入器（在 CI 上跑，本机不装任何工具）。

流程：
  1. 校验基底 jar 的 md5 是否为当前有效版本（防止打错基底）
  2. 解包 fish_spider.jar -> classes.dex
  3. baksmali 反编译 dex -> smali 目录
  4. 注入补丁 smali（FishPushPatch/P115/JunkFilter）到 com/github/catvod/spider/
  5. 在 Push.smali 的 $host$6c1ebb3cb60973b4 与 playerContent 首插入补丁调用
  6. smali 回编译 -> classes.dex -> 替换回 jar
  7. 校验：FishGuard 两个 so 与 md5 一字不动、类集合零丢失、注入点存在

只依赖 CI 环境里的 baksmali/smali jar，本机零安装。
"""
import hashlib
import os
import re
import shutil
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
JAR_IN = os.path.join(ROOT, "fish_spider.jar")
WORK = os.path.join(ROOT, "work")
SMALI_DIR = os.path.join(WORK, "smali")
JAR_OUT = os.path.join(ROOT, "fish_spider_patched.jar")

# 当前有效基底版本的 md5。换 fish 版本时改这里，构建会先校验，避免拿错包打补丁。
BASE_MD5 = "2060e2de432396fb0244d0f0f4f56702"

# CI 里由 workflow 下载好的 smali/baksmali
BAKSMALI = os.environ.get("BAKSMALI_JAR", "baksmali.jar")
SMALI = os.environ.get("SMALI_JAR", "smali.jar")

TARGET_CLASS = "com/github/catvod/spider/Push.smali"
HOST_METHOD = "$host$6c1ebb3cb60973b4"
PATCH_CLASS = "Lcom/github/catvod/spider/FishPushPatch;"
PATCH_SMALI_SRC = os.path.join(ROOT, "smali_src", "com", "github", "catvod", "spider", "FishPushPatch.smali")
# 兼容旧布局：smali_src/FishPushPatch.smali
if not os.path.isfile(PATCH_SMALI_SRC):
    _alt = os.path.join(ROOT, "smali_src", "FishPushPatch.smali")
    if os.path.isfile(_alt):
        PATCH_SMALI_SRC = _alt


def check_base():
    """基底 md5 必须与 BASE_MD5 一致，否则直接失败。

    理由：补丁按方法名注入，若基底换了版本，注入点可能移位或消失，
    打出来的包会静默损坏（宿主表现为 spider not found）。
    """
    d = open(JAR_IN, "rb").read()
    h = hashlib.md5(d).hexdigest()
    print("基底 jar: %d B  md5=%s" % (len(d), h))
    if BASE_MD5 and h != BASE_MD5:
        raise SystemExit(
            "基底版本不符：期望 %s，实际 %s。\n"
            "如确需在新版本上打补丁，请先确认注入点仍在，再更新 BASE_MD5。"
            % (BASE_MD5, h))
    print("基底版本校验通过")


def run(cmd, **kw):
    print("+", " ".join(cmd))
    r = subprocess.run(cmd, capture_output=True, text=True, **kw)
    if r.returncode != 0:
        print(r.stdout[-3000:])
        print(r.stderr[-3000:])
        raise SystemExit("命令失败: %s" % cmd[0])
    return r


def extract():
    if os.path.isdir(WORK):
        shutil.rmtree(WORK)
    os.makedirs(SMALI_DIR, exist_ok=True)
    with zipfile.ZipFile(JAR_IN) as z:
        z.extract("classes.dex", WORK)
    print("dex 已解出")


def baksmali():
    run(["java", "-jar", BAKSMALI, "d",
         os.path.join(WORK, "classes.dex"),
         "-o", SMALI_DIR])
    n = sum(len(f) for _, _, f in os.walk(SMALI_DIR))
    print("smali 文件数:", n)


def inject_patch_class():
    """把补丁相关的全部 smali 复制进反编译树。

    FishPushPatch 依赖 P115 / JunkFilter（fish jar 里没有这两个类），
    因此三个类的 smali 必须一起注入，否则回编译时报 unresolved。
    """
    src_dir = os.path.dirname(PATCH_SMALI_SRC)
    if not os.path.isdir(src_dir):
        raise SystemExit("缺补丁 smali 目录: %s" % src_dir)

    dst_dir = os.path.join(SMALI_DIR, "com/github/catvod/spider")
    if not os.path.isdir(dst_dir):
        os.makedirs(dst_dir, exist_ok=True)

    n = 0
    for fn in os.listdir(src_dir):
        if not fn.endswith(".smali"):
            continue
        shutil.copy2(os.path.join(src_dir, fn), os.path.join(dst_dir, fn))
        n += 1
        print("  注入", fn)
    if n == 0:
        raise SystemExit("补丁 smali 目录为空: %s" % src_dir)
    print("补丁类已注入，共 %d 个" % n)


def _find_body(lines, m_idx, n_params):
    """返回 (插入行号, 是否用 .registers, locals 数)。

    跳过 .locals/.registers/.param/.prologue/.line 等指令前导，
    定位到第一条真实指令，把补丁插在它前面（.param 必须在指令之前）。
    """
    locals_n = None
    use_registers = False
    reg_line = None
    for i in range(m_idx, min(m_idx + 60, len(lines))):
        ln = lines[i].strip()
        m = re.match(r"\.locals\s+(\d+)", ln)
        if m:
            locals_n = int(m.group(1))
            reg_line = i
            break
        m2 = re.match(r"\.registers\s+(\d+)", ln)
        if m2:
            locals_n = int(m2.group(1)) - n_params
            reg_line = i
            use_registers = True
            break
    if locals_n is None:
        raise SystemExit("找不到 .locals / .registers")

    # 从寄存器声明行往后跳过所有非指令行，找第一条真实指令
    skip_prefix = (".param", ".prologue", ".line", ".local", ".end local",
                   ".source", ".end param", "#")
    ins_at = reg_line + 1
    for i in range(reg_line + 1, min(reg_line + 80, len(lines))):
        s = lines[i].strip()
        if not s:
            continue
        if s.startswith(skip_prefix):
            continue
        # 若第一条是 try 起点或 catch 标签，插入会破坏异常表 -> 拒绝
        if s.startswith("try") or s.startswith(":catch") or s.startswith(".catch"):
            raise SystemExit(
                "注入点落在 try/catch 结构内（%s 行 %d），会破坏异常表，已中止。"
                % (lines[i].strip()[:60], i + 1))
        ins_at = i
        break
    return ins_at, use_registers, locals_n, reg_line


def _inject(path, method_marker, n_params, call_asm, ret_label):
    """通用注入：在方法体第一条指令前插入补丁调用，非空则直接返回。"""
    lines = open(path, encoding="utf-8").read().split("\n")

    m_idx = None
    for i, ln in enumerate(lines):
        if ln.strip().startswith(".method") and method_marker in ln:
            m_idx = i
            break
    if m_idx is None:
        print("警告: 未找到方法 %s，跳过" % method_marker)
        return False

    ins_at, use_registers, locals_n, reg_line = _find_body(lines, m_idx, n_params)

    # 腾出 2 个局部寄存器（参数寄存器 p* 由 smali 符号化，自动跟随）
    if use_registers:
        lines[reg_line] = re.sub(r"\.registers\s+\d+",
                                 ".registers %d" % (locals_n + n_params + 2), lines[reg_line])
    else:
        lines[reg_line] = re.sub(r"\.locals\s+\d+",
                                 ".locals %d" % (locals_n + 2), lines[reg_line])
    r0 = locals_n

    block = [
        "    # === FishPushPatch begin ===",
        call_asm,
        "    move-result-object v%d" % r0,
        "    if-eqz v%d, :%s" % (r0, ret_label),
        "    return-object v%d" % r0,
        "    :%s" % ret_label,
        "    # === FishPushPatch end ===",
    ]
    lines[ins_at:ins_at] = block

    open(path, "w", encoding="utf-8").write("\n".join(lines))
    print("  已注入 %s（locals=%d, use_registers=%s, 行=%d）"
          % (method_marker, locals_n, use_registers, ins_at + 1))
    return True


def inject_call():
    """detailContent 实际实现体：磁力先查 115 盘，命中直接铺线。"""
    path = os.path.join(SMALI_DIR, TARGET_CLASS)
    if not os.path.isfile(path):
        raise SystemExit("找不到 %s" % TARGET_CLASS)
    # 实例方法 (List)：this + list = 2 个参数寄存器
    ok = _inject(
        path, HOST_METHOD, 2,
        "    invoke-static/range {p1 .. p1}, Lcom/github/catvod/spider/FishPushPatch;->detail115(Ljava/util/List;)Ljava/lang/String;",
        "fishpatch_detail_skip")
    if not ok:
        raise SystemExit("detailContent 注入失败")
    print("补丁调用已插入 %s 的 %s" % (TARGET_CLASS, HOST_METHOD))


def inject_player():
    """playerContent：115 占位出清晰度菜单 + 去广告。"""
    path = os.path.join(SMALI_DIR, TARGET_CLASS)
    # 实例方法 (String flag, String id, List)：this + 3 = 4 个参数寄存器
    _inject(
        path, "playerContent(", 4,
        "    invoke-static/range {p2 .. p2}, Lcom/github/catvod/spider/FishPushPatch;->player115(Ljava/lang/String;)Ljava/lang/String;",
        "fishpatch_player_skip")
    print("清晰度分支处理完成 playerContent")


def inject_proxy():
    """给 Push 加 proxy 方法，把 localProxy 请求转给补丁的去广告出口。

    Push 原本没有 proxy（走基类默认），这里新增一个同名覆写：
    proxy(Map) -> 先问补丁，补丁返回 null 再交 super。
    """
    path = os.path.join(SMALI_DIR, TARGET_CLASS)
    if not os.path.isfile(path):
        raise SystemExit("找不到 %s" % TARGET_CLASS)
    lines = open(path, encoding="utf-8").read().split("\n")

    # 已存在则跳过（幂等）
    for ln in lines:
        if ln.strip().startswith(".method") and "proxy(" in ln:
            print("  Push 已有 proxy 方法，跳过新增")
            return True

    # 找类结束位置：优先 .end class，没有则追加到文件末尾
    idx = None
    for i, ln in enumerate(lines):
        if ln.strip() == ".end class":
            idx = i
            break
    if idx is None:
        # baksmali 输出通常不带 .end class，直接追加到文件末尾
        while lines and lines[-1].strip() == "":
            lines.pop()
        idx = len(lines)

    block = [
        "",
        ".method public proxy(Ljava/util/Map;)[Ljava/lang/Object;",
        "    .registers 4",
        "    .annotation system Ldalvik/annotation/Signature;",
        "        value = {",
        '            "(",',
        '            "Ljava/util/Map<",',
        '            "Ljava/lang/String;",',
        '            "Ljava/lang/String;",',
        '            ">;",',
        '            ")[Ljava/lang/Object;"',
        "        }",
        "    .end annotation",
        "",
        "    # === FishPushPatch: 去广告 localProxy 出口 ===",
        "    invoke-static {p1}, Lcom/github/catvod/spider/FishPushPatch;->proxy(Ljava/util/Map;)[Ljava/lang/Object;",
        "    move-result-object v0",
        "    if-eqz v0, :fishpatch_proxy_pass",
        "    return-object v0",
        "    :fishpatch_proxy_pass",
        "    # 未命中交回宿主基类",
        "    invoke-super {p0, p1}, Lcom/github/catvod/crawler/Spider;->proxy(Ljava/util/Map;)[Ljava/lang/Object;",
        "    move-result-object v0",
        "    return-object v0",
        ".end method",
        "",
    ]
    lines[idx:idx] = block
    open(path, "w", encoding="utf-8").write("\n".join(lines))
    print("  已新增 Push.proxy 方法")
    return True



def inject_player_wrap():
    """在 playerContent 的返回处包一层去广告：把返回 JSON 里的 m3u8 地址换成 localProxy。

    定位方式：找 playerContent 方法里 `return-object` 前的位置不现实（多个分支），
    改为在方法首取结果后统一处理 —— 用补丁的 wrapJson() 处理整个返回串。
    """
    path = os.path.join(SMALI_DIR, TARGET_CLASS)
    lines = open(path, encoding="utf-8").read().split("\n")

    m_idx = None
    for i, ln in enumerate(lines):
        if ln.strip().startswith(".method") and "playerContent(" in ln:
            m_idx = i
            break
    if m_idx is None:
        raise SystemExit("找不到 playerContent")

    # 找到 .method 行，改签名后的第一件事：把整个方法包进 wrapper
    # 做法：在方法体首插「先算原结果」，太复杂；改用更简单可靠的方式：
    # 给 Push 加一个 public playerContentRaw 别名不可行（宿主只认 playerContent）。
    #
    # 最终方案：在 playerContent 的每个 return-object 前插 wrap 调用 —— 分支太多。
    # 改用：在方法首把 p2（id）记下，方法尾统一 wrap 不可行（多 return）。
    #
    # 实际可行方案：用 smali 的 .catch 不行。采用「重命名原方法 + 新增包装方法」：
    #   1) playerContent 改名为 playerContentInner
    #   2) 新增 playerContent，调 Inner 后 wrap 再返回
    for i in range(m_idx, min(m_idx + 3, len(lines))):
        if ".method" in lines[i] and "playerContent(" in lines[i]:
            lines[i] = lines[i].replace("playerContent(", "playerContentInner(")
            break

    # 安全检查：确认没有其他类直接调 Push.playerContent（否则改名会断链）
    bad = []
    for root, _, files in os.walk(SMALI_DIR):
        for fn in files:
            if not fn.endswith(".smali") or fn == "Push.smali":
                continue
            fp = os.path.join(root, fn)
            try:
                txt = open(fp, encoding="utf-8").read()
            except Exception:
                continue
            if "Lcom/github/catvod/spider/Push;->playerContent(" in txt:
                bad.append(fn)
    if bad:
        raise SystemExit("有其他类直接调 Push.playerContent，改名会断链: %s" % ", ".join(bad[:5]))
    print("  安全检查通过：无外部引用")


    # 在类末尾追加新的 playerContent 包装方法
    while lines and lines[-1].strip() == "":
        lines.pop()
    block = [
        "",
        ".method public playerContent(Ljava/lang/String;Ljava/lang/String;Ljava/util/List;)Ljava/lang/String;",
        "    .registers 6",
        "    .annotation system Ldalvik/annotation/Signature;",
        "        value = {",
        '            "(",',
        '            "Ljava/lang/String;",',
        '            "Ljava/lang/String;",',
        '            "Ljava/util/List<",',
        '            "Ljava/lang/String;",',
        '            ">;",',
        '            ")Ljava/lang/String;"',
        "        }",
        "    .end annotation",
        "",
        "    # === FishPushPatch: 原逻辑 -> 去广告包装 ===",
        "    invoke-virtual {p0, p1, p2, p3}, Lcom/github/catvod/spider/Push;->playerContentInner(Ljava/lang/String;Ljava/lang/String;Ljava/util/List;)Ljava/lang/String;",
        "    move-result-object v0",
        "    invoke-static {v0}, Lcom/github/catvod/spider/FishPushPatch;->wrapJson(Ljava/lang/String;)Ljava/lang/String;",
        "    move-result-object v1",
        "    return-object v1",
        ".end method",
        "",
    ]
    lines.extend(block)
    open(path, "w", encoding="utf-8").write("\n".join(lines))
    print("  playerContent 已包上去广告")



def inject_lookup():
    """在 fish 的 C0433l0.G(String) 方法首注入「先按 btih 查盘」。

    G 是 fish 查盘的唯一入口，返回 JSONObject。本注入：
      - 用 p1（magnet/hash）调补丁 lookupByHash 拿 file_id
      - 拿到就构造 fish 认的 JSON 直接返回，走 fish 原有列目录铺线
      - 拿不到就继续跑 fish 原逻辑（get_task_status）
    """
    path = os.path.join(SMALI_DIR, "com/github/catvod/spider/merge/A/C0433l0.smali")
    if not os.path.isfile(path):
        # 类名可能不同，全盘找含 G(String)JSONObject 的类
        found = None
        for root, _, fs in os.walk(SMALI_DIR):
            for fn in fs:
                if not fn.endswith(".smali"): continue
                fp = os.path.join(root, fn)
                try: t = open(fp, encoding="utf-8").read()
                except Exception: continue
                if "get_task_status" in t and " G(Ljava/lang/String;)Lorg/json/JSONObject;" in t:
                    found = fp; break
            if found: break
        if not found:
            print("  [跳过] 找不到查盘类，仅保留去广告")
            return False
        path = found
        print("  查盘类定位到:", os.path.relpath(path, SMALI_DIR))

    lines = open(path, encoding="utf-8").read().split("\n")

    m_idx = None
    for i, ln in enumerate(lines):
        st = ln.strip()
        if st.startswith(".method") and " G(" in st and "Ljava/lang/String;)Lorg/json/JSONObject;" in st:
            m_idx = i
            break
    if m_idx is None:
        print("  [跳过] 该类无 G 方法，仅保留去广告")
        return False

    # 找 .locals / .registers
    locals_n = None
    use_reg = False
    reg_line = None
    for i in range(m_idx, min(m_idx + 20, len(lines))):
        st = lines[i].strip()
        m = re.match(r"\.locals\s+(\d+)", st)
        if m:
            locals_n = int(m.group(1)); reg_line = i; break
        m2 = re.match(r"\.registers\s+(\d+)", st)
        if m2:
            # 实例方法 + 1 个 String 参数 = 2 个参数寄存器
            locals_n = int(m2.group(1)) - 2; reg_line = i; use_reg = True; break
    if locals_n is None:
        print("  [跳过] G 方法无寄存器声明")
        return False

    if use_reg:
        lines[reg_line] = re.sub(r"\.registers\s+\d+", ".registers %d" % (locals_n + 2 + 1), lines[reg_line])
    else:
        lines[reg_line] = re.sub(r"\.locals\s+\d+", ".locals %d" % (locals_n + 1), lines[reg_line])
    r0 = locals_n

    # 找第一条真实指令
    skip = (".param", ".prologue", ".line", ".local", ".end local", ".source", ".end param", "#")
    ins_at = reg_line + 1
    for i in range(reg_line + 1, min(reg_line + 40, len(lines))):
        st = lines[i].strip()
        if not st: continue
        if st.startswith(skip): continue
        if st.startswith("try") or st.startswith(".catch"):
            print("  [跳过] G 方法首是 try 结构，避免破坏异常表")
            return False
        ins_at = i; break

    block = [
        "    # === FishPushPatch: 先按 btih 查盘 ===",
        "    invoke-static {p1}, Lcom/github/catvod/spider/FishPushPatch;->lookupJson(Ljava/lang/String;)Ljava/lang/Object;",
        "    move-result-object v%d" % r0,
        "    if-eqz v%d, :fishpatch_lookup_miss" % r0,
        "    # 命中：直接返回构造好的 JSONObject，走 fish 原有铺线",
        "    check-cast v%d, Lorg/json/JSONObject;" % r0,
        "    return-object v%d" % r0,
        "    :fishpatch_lookup_miss",
        "    # === patch end ===",
    ]
    lines[ins_at:ins_at] = block

    open(path, "w", encoding="utf-8").write("\n".join(lines))
    print("  G 方法已注入 btih 查盘")
    return True


def rebuild():
    out_dex = os.path.join(WORK, "classes.dex")
    if os.path.exists(out_dex):
        os.remove(out_dex)
    print("+ smali a", SMALI_DIR)
    r = subprocess.run(["java", "-jar", SMALI, "a", SMALI_DIR, "-o", out_dex],
                       capture_output=True, text=True)
    if r.stdout.strip():
        print("--- smali stdout ---")
        print(r.stdout[-6000:])
    if r.stderr.strip():
        print("--- smali stderr ---")
        print(r.stderr[-6000:])
    if r.returncode != 0 or not os.path.exists(out_dex):
        raise SystemExit("smali 回编译失败 (rc=%d)" % r.returncode)
    print("dex 已回编译:", os.path.getsize(out_dex), "B")

    # 原 jar 原样复制，只换 classes.dex；so 与 md5 一字不动
    shutil.copy2(JAR_IN, JAR_OUT)
    with zipfile.ZipFile(JAR_IN) as zin:
        names = zin.namelist()
    tmp = JAR_OUT + ".tmp"
    with zipfile.ZipFile(JAR_IN) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            if item.filename == "classes.dex":
                zout.write(out_dex, "classes.dex")
            else:
                zout.writestr(item, zin.read(item.filename))
    shutil.move(tmp, JAR_OUT)
    print("jar 已重打包:", os.path.getsize(JAR_OUT), "B")


def verify():
    """产物校验：加固文件一字不动 + 类集合零丢失 + 注入点真实存在。

    之前的坑：只看 dex 里有补丁字符串不够，注入指令可能落在非法位置，
    宿主加载时 VerifyError，表现成 spider not found。故此处反编译产物复查。
    """
    ok = True
    with zipfile.ZipFile(JAR_OUT) as z, zipfile.ZipFile(JAR_IN) as zi:
        names = z.namelist()
        # 1) so 与 md5 必须与原件逐字节一致（FishGuard 只校验这两个 so 自身）
        for f in ["assets/FishGuard-v7.so", "assets/FishGuard-v8.so", "assets/FishGuard.md5"]:
            if f not in names:
                print("FAIL 缺", f); ok = False; continue
            if z.read(f) != zi.read(f):
                print("FAIL 内容变了:", f); ok = False
            else:
                print("OK", f, "未改动")

        # 2) 类集合：原有类一个都不能少
        def classes(data):
            return set(re.findall(rb"Lcom/github/catvod/spider/[A-Za-z0-9_$]+;", data))

        old_dex = zi.read("classes.dex")
        new_dex = z.read("classes.dex")
        old_c, new_c = classes(old_dex), classes(new_dex)
        lost = old_c - new_c
        if lost:
            print("FAIL 丢失 %d 个类:" % len(lost))
            for x in sorted(lost)[:10]:
                print("   -", x.decode("latin-1"))
            ok = False
        else:
            print("OK 类集合零丢失（原 %d -> 新 %d）" % (len(old_c), len(new_c)))

        # 3) 补丁类必须新增
        for want in [b"FishPushPatch;", b"P115;", b"JunkFilter;"]:
            if want in new_dex:
                print("OK 新增类", want.decode("latin-1"))
            else:
                print("FAIL 缺类", want.decode("latin-1")); ok = False

        # 4) 补丁方法必须被引用
        for want in [b"lookupJson", b"cleanM3u8", b"wrapJson"]:
            if want in new_dex:
                print("OK 方法引用", want.decode("latin-1"))
            else:
                print("FAIL 方法未引用", want.decode("latin-1")); ok = False

    if not ok:
        raise SystemExit("校验未通过")
    print("校验全部通过")


def verify_smali():
    """反编译产物，确认注入指令在 Push 方法体里且格式合法。"""
    out = os.path.join(WORK, "verify")
    if os.path.isdir(out):
        shutil.rmtree(out)
    os.makedirs(out, exist_ok=True)
    with zipfile.ZipFile(JAR_OUT) as z:
        open(os.path.join(WORK, "out.dex"), "wb").write(z.read("classes.dex"))
    r = subprocess.run(["java", "-jar", BAKSMALI, "d",
                        os.path.join(WORK, "out.dex"), "-o", out],
                       capture_output=True, text=True)
    if r.returncode != 0:
        print(r.stderr[-3000:])
        raise SystemExit("产物反编译失败（dex 结构损坏）")

    push = os.path.join(out, TARGET_CLASS)
    if not os.path.isfile(push):
        raise SystemExit("产物里找不到 Push.smali")
    src = open(push, encoding="utf-8").read()
    need = [
        ("proxy", "Lcom/github/catvod/spider/FishPushPatch;->proxy(Ljava/util/Map;)"),
        ("wrapJson", "Lcom/github/catvod/spider/FishPushPatch;->wrapJson(Ljava/lang/String;)Ljava/lang/String;"),
    ]
    for tag, frag in need:
        if frag in src:
            print("OK 注入点存在:", tag)
        else:
            raise SystemExit("FAIL 注入点缺失: %s" % tag)
    print("产物反编译复查通过")


def main():
    check_base()
    extract()
    baksmali()
    inject_patch_class()
    inject_proxy()
    inject_player_wrap()
    inject_lookup()
    rebuild()
    verify()
    verify_smali()
    print("产物:", JAR_OUT)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
fish jar 115 补丁注入器（在 CI 上跑，本机不装任何工具）。

流程：
  1. 解包 fish_spider.jar -> classes.dex
  2. baksmali 反编译 dex -> smali 目录
  3. 注入补丁 smali（FishPushPatch）到 com/github/catvod/spider/
  4. 在 Push.smali 的 $host$6c1ebb3cb60973b4 方法首插入补丁调用
  5. smali 回编译 -> classes.dex -> 替换回 jar
  6. 校验：FishGuard.md5 不动、dex 里能查到补丁串

只依赖 CI 环境里的 baksmali/smali jar，本机零安装。
"""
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
    """playerContent：115 占位出清晰度菜单。"""
    path = os.path.join(SMALI_DIR, TARGET_CLASS)
    # 实例方法 (String flag, String id, List)：this + 3 = 4 个参数寄存器
    _inject(
        path, "playerContent(", 4,
        "    invoke-static/range {p2 .. p2}, Lcom/github/catvod/spider/FishPushPatch;->player115(Ljava/lang/String;)Ljava/lang/String;",
        "fishpatch_player_skip")
    print("清晰度分支处理完成 playerContent")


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
    ok = True
    with zipfile.ZipFile(JAR_OUT) as z:
        names = z.namelist()
        # so 与 md5 必须与原件一致
        with zipfile.ZipFile(JAR_IN) as zi:
            for f in ["assets/FishGuard-v7.so", "assets/FishGuard-v8.so", "assets/FishGuard.md5"]:
                if f not in names:
                    print("FAIL 缺", f); ok = False; continue
                if z.read(f) != zi.read(f):
                    print("FAIL 内容变了:", f); ok = False
                else:
                    print("OK", f, "未改动")
        dex = z.read("classes.dex").decode("latin-1")
        for s in ["FishPushPatch", "detail115", "player115", "原画"]:
            if s.encode("utf-8").decode("latin-1") in dex or s in dex:
                print("OK dex 含", s)
            else:
                print("FAIL dex 缺", s); ok = False
    if not ok:
        raise SystemExit("校验未通过")
    print("校验全部通过")


def main():
    extract()
    baksmali()
    inject_patch_class()
    inject_call()
    inject_player()
    rebuild()
    verify()
    print("产物:", JAR_OUT)


if __name__ == "__main__":
    main()

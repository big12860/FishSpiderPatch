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


def inject_call():
    """在 Push 的 $host$6c1ebb3cb60973b4 方法体首行插入补丁调用。"""
    path = os.path.join(SMALI_DIR, TARGET_CLASS)
    if not os.path.isfile(path):
        raise SystemExit("找不到 %s" % TARGET_CLASS)

    src = open(path, encoding="utf-8").read()
    lines = src.split("\n")

    # 定位目标方法
    m_idx = None
    for i, ln in enumerate(lines):
        if ln.strip().startswith(".method") and HOST_METHOD in ln:
            m_idx = i
            break
    if m_idx is None:
        raise SystemExit("找不到方法 %s" % HOST_METHOD)

    # 找方法体的寄存器数与 .locals / .registers
    locals_n = 0
    body_start = None
    use_registers = False
    for i in range(m_idx, min(m_idx + 40, len(lines))):
        ln = lines[i].strip()
        m = re.match(r"\.locals\s+(\d+)", ln)
        if m:
            locals_n = int(m.group(1))
            body_start = i + 1
            break
        m2 = re.match(r"\.registers\s+(\d+)", ln)
        if m2:
            # .registers = locals + params；参数在寄存器末尾
            total = int(m2.group(1))
            # 本方法 1 个参数(List)，占 1 个寄存器
            locals_n = total - 1
            body_start = i + 1
            use_registers = True
            break
    if body_start is None:
        raise SystemExit("找不到 .locals 或 .registers")

    # 提升寄存器腾出 2 个给补丁用
    if use_registers:
        lines[body_start - 1] = ".registers %d" % (locals_n + 1 + 2)
    else:
        lines[body_start - 1] = ".locals %d" % (locals_n + 2)
    r0 = locals_n
    r1 = locals_n + 1

    # 补丁调用：拿 list 参数 -> 调 detail115 -> 非空则 return-object
    # 方法签名通常是 (Ljava/util/List;)Ljava/lang/String;
    inject = [
        "",
        "    # === FishPushPatch: 115 老磁力优先查盘 ===",
        "    invoke-static {p1}, Lcom/github/catvod/spider/FishPushPatch;->detail115(Ljava/util/List;)Ljava/lang/String;",
        "    move-result-object v%d" % r0,
        "    if-eqz v%d, :patch_skip" % r0,
        "    return-object v%d" % r0,
        "    :patch_skip",
        "    # === patch end ===",
        "",
    ]
    lines[body_start:body_start] = inject

    open(path, "w", encoding="utf-8").write("\n".join(lines))
    print("补丁调用已插入 %s 的 %s" % (TARGET_CLASS, HOST_METHOD))


def inject_player():
    """playerContent 同样插入 115 清晰度分支。"""
    path = os.path.join(SMALI_DIR, TARGET_CLASS)
    src = open(path, encoding="utf-8").read()
    lines = src.split("\n")

    m_idx = None
    for i, ln in enumerate(lines):
        if ln.strip().startswith(".method") and "playerContent(" in ln:
            m_idx = i
            break
    if m_idx is None:
        print("警告: 未找到 playerContent，跳过清晰度注入")
        return

    locals_n = 0
    body_start = None
    use_registers = False
    for i in range(m_idx, min(m_idx + 40, len(lines))):
        m = re.match(r"\.locals\s+(\d+)", lines[i].strip())
        if m:
            locals_n = int(m.group(1))
            body_start = i + 1
            break
        m2 = re.match(r"\.registers\s+(\d+)", lines[i].strip())
        if m2:
            # 本方法 3 个参数 (String, String, List)，占 3 个寄存器
            locals_n = int(m2.group(1)) - 3
            body_start = i + 1
            use_registers = True
            break
    if body_start is None:
        print("警告: playerContent 无 .locals/.registers，跳过")
        return

    if use_registers:
        lines[body_start - 1] = ".registers %d" % (locals_n + 3 + 2)
    else:
        lines[body_start - 1] = ".locals %d" % (locals_n + 2)
    r0 = locals_n
    inject = [
        "",
        "    # === FishPushPatch: 115 清晰度菜单 ===",
        "    invoke-static {p2}, Lcom/github/catvod/spider/FishPushPatch;->player115(Ljava/lang/String;)Ljava/lang/String;",
        "    move-result-object v%d" % r0,
        "    if-eqz v%d, :pp_skip" % r0,
        "    return-object v%d" % r0,
        "    :pp_skip",
        "    # === patch end ===",
        "",
    ]
    lines[body_start:body_start] = inject
    open(path, "w", encoding="utf-8").write("\n".join(lines))
    print("清晰度分支已插入 playerContent")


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

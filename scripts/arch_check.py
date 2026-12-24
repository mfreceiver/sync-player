#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""scripts/arch_check.py — 架构依赖方向检查器（“只减不增”白名单基线）。

扫描 app/src/main/java/cn/vectory/syncplayer/**/*.kt，按“包 + 文件职责”把每个文件归入一个
组件（component），解析文件间的引用，然后检查 5 条规则：

  layering                       分层依赖矩阵：下层不得引用上层（见 LAYER_MATRIX）
  scc_cycle                      非根包之间的强连通分量（2 节点及 3+ 节点环），逐边记录
  legacy_storage_port            生产代码引用 LegacySyncStoragePort（构造器默认参数/全限定/同包均记入）
  module_outside_di              Hilt @Module 写在 di/ 包之外（含 import 别名与全限定 @dagger.Module）
  screen_progress_subscription   sync/SyncPreviewScreen.kt 顶层 Composable 直接 collectAsState 订阅 viewModel.progress

解析范围：常规 import、多行/带空格/星号/别名 import（import … as …）、全限定引用（cn.vectory.syncplayer.x.Y.Z）、
同包可见调用（含扩展函数接收者调用）；忽略注释（含 KDoc、嵌套块注释）与字符串字面量（仅保留 "${…}" 模板表达式）；
排除生成符号 R / BuildConfig；package 声明与路径不一致或无法解析的站内引用会直接报错。

白名单 scripts/arch_baseline.json 只记录“当前真实存在的存量违例”：
  * 新增违例（actual − baseline ≠ ∅）                    → 退出 1
  * 过时条目（baseline − actual ≠ ∅，旧债已修复但未删减） → 退出 1，提示运行 --prune-baseline
  * 白名单扩容（相对 --baseline-ref 或 git 历史）         → 退出 1（基准不可读同样退出 1）
白名单只能通过 --prune-baseline 变小；新增条目一律拒绝（确属误报需人工复审并修正规则，而非扩白名单）。

用法：
  python3 scripts/arch_check.py                   # 检查（默认）
  python3 scripts/arch_check.py --self-test       # 夹具自测
  python3 scripts/arch_check.py --list            # 列出全部存量违例（标注 白名单/新增）
  python3 scripts/arch_check.py --prune-baseline  # 只删过时条目，然后重新检查
  python3 scripts/arch_check.py --write-baseline  # 初始化白名单（文件已存在则拒绝）
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import tempfile
from collections import OrderedDict, defaultdict
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

ROOT_PKG = "cn.vectory.syncplayer"
SRC_PARTS = ("app", "src", "main", "java") + tuple(ROOT_PKG.split("."))
BASELINE_RELPATH = "scripts/arch_baseline.json"
GENERATED_SYMBOLS = {"R", "BuildConfig"}
LEGACY_PORT = "LegacySyncStoragePort"
DUAL_VOLUME_PORT = "DualVolumeSyncStoragePort"
SYNC_UI_STEMS = {"SyncPreviewScreen", "SyncRunningContent", "SyncPreviewViewModel", "HostFingerprintViewModel"}
SCREEN_PROGRESS_FILES = {"sync/SyncPreviewScreen.kt": "SyncPreviewScreen"}

FEATURE_COMPONENTS = ("browser", "player", "imageviewer", "settings")
FIXED_COMPONENTS = (
    "app_root", "domain", "data", "storage", "crypto", "provider", "security", "debug",
    "di", "navigation", "ui", "audio", "sync_usecase", "sync_port_impl", "sync_ui", "adapter_remote",
    "playback",
)
ALL_COMPONENTS = set(FIXED_COMPONENTS) | set(FEATURE_COMPONENTS)

RULE_LAYERING = "layering"
RULE_SCC = "scc_cycle"
RULE_LEGACY_PORT = "legacy_storage_port"
RULE_MODULE_OUTSIDE_DI = "module_outside_di"
RULE_SCREEN_PROGRESS = "screen_progress_subscription"
RULES = (RULE_LAYERING, RULE_SCC, RULE_LEGACY_PORT, RULE_MODULE_OUTSIDE_DI, RULE_SCREEN_PROGRESS)
_LEGACY_RULE_ALIASES = {"module_in_viewmodel_or_screen": RULE_MODULE_OUTSIDE_DI}
RULE_TITLES = {
    RULE_LAYERING: "分层依赖矩阵（下层引用上层）",
    RULE_SCC: "包级强连通分量（循环依赖）",
    RULE_LEGACY_PORT: "生产代码引用 LegacySyncStoragePort",
    RULE_MODULE_OUTSIDE_DI: "@Module 写在 di/ 包之外",
    RULE_SCREEN_PROGRESS: "SyncPreviewScreen 顶层 Composable 直接订阅 progress",
}
BASELINE_NOTE = (
    "架构违例白名单（只减不增）。条目格式与规则见 scripts/arch_check.py；不绑定行号。"
    "修复旧债后运行 `python3 scripts/arch_check.py --prune-baseline` 删减过时条目；"
    "禁止手工新增条目（新增违例会直接使检查失败）。"
)


def _build_layer_matrix() -> Dict[str, Set[str]]:
    features = set(FEATURE_COMPONENTS)
    feature_ui = features | {"sync_ui"}
    sync_lower = {"sync_usecase", "sync_port_impl", "adapter_remote"}
    m: Dict[str, Set[str]] = {"domain": ALL_COMPONENTS - {"domain"}}
    for c in ("data", "storage", "crypto", "provider"):
        m[c] = sync_lower | feature_ui | {"ui", "navigation", "playback"}
    # sync 不得命名装配根（Activity / Application）：后台入口的 PendingIntent 经 sync 自己的契约
    # （SyncContentIntentFactory）取得，目标 Activity 与导航 extras 只在 di 接线（ADR-016）
    for c in sync_lower:
        m[c] = feature_ui | {"playback", "app_root"}
    m["ui"] = feature_ui | {"data", "provider", "navigation", "playback"}
    for f in FEATURE_COMPONENTS:
        m[f] = (features - {f}) | {"sync_ui", "navigation", "di"}
        if f == "settings":
            # settings 不是查看方：不得引用 playback（查看器契约只服务 browser / player / imageviewer）
            m[f] = m[f] | {"playback"}
    m["sync_ui"] = features | {"navigation", "di", "playback", "app_root"}
    # 没有独立分层的组件只禁 playback：查看器契约不得蔓延到 app_root / audio / security / debug
    for c in ("app_root", "audio", "security", "debug"):
        m[c] = {"playback"}
    # playback = 查看器契约层（队列 / 撤销）：叶子之上只许引用 domain；
    # 只有 browser / player / imageviewer、navigation、di 可以引用它
    m["playback"] = ALL_COMPONENTS - {"playback", "domain"}
    return m


LAYER_MATRIX = _build_layer_matrix()


def component_of(pkg: str, stem: str, declared: Set[str]) -> str:
    """包 + 文件职责 → 组件。pkg 为相对 ROOT_PKG 的包名（根包为 ""）。"""
    if not pkg:
        return "app_root"
    top = pkg.split(".")[0]
    if top == "sync":
        if pkg == "sync":
            if stem in SYNC_UI_STEMS:
                return "sync_ui"
            if DUAL_VOLUME_PORT in declared:
                return "sync_port_impl"
            return "sync_usecase"
        if pkg.startswith("sync.smb") or pkg.startswith("sync.sftp"):
            return "adapter_remote"
        return "sync_usecase"
    return top


def _layer_description() -> List[Tuple[str, str]]:
    """供 --help / 文档使用的矩阵说明。"""
    feats = "/".join(FEATURE_COMPONENTS)
    sync_lower = "sync_usecase/sync_port_impl/adapter_remote"
    feature_ui = f"功能包({feats})/sync_ui"
    return [
        ("domain", "其余全部组件（叶子层）"),
        ("data/storage/crypto/provider", f"{sync_lower}、{feature_ui}、ui、navigation、playback"),
        (sync_lower, f"{feature_ui}、playback、app_root"),
        ("ui", f"{feature_ui}、data、provider、navigation、playback"),
        (f"功能包({feats}) 之一", "其余功能包、sync_ui、navigation、di（settings 另禁 playback）"),
        ("sync_ui", f"{feats}、navigation、di、playback、app_root"),
        ("playback", "其余全部组件（仅可引用 domain 与自身）"),
        ("app_root/audio/security/debug", "playback（其余不受限）"),
    ]


# ----------------------------------------------------------------------------
# Kotlin 源码文本处理
# ----------------------------------------------------------------------------

def _blank(text: str) -> str:
    return re.sub(r"[^\n]", " ", text)


def _match_delim(text: str, open_idx: int, open_ch: str, close_ch: str) -> int:
    """返回与 text[open_idx] 配对的闭合符号下标；跳过字符串字面量与类型尖括号中的 `->`；找不到返回 -1。"""
    depth = 0
    i, n = open_idx, len(text)
    is_angle = (open_ch == "<" and close_ch == ">")
    while i < n:
        c = text[i]
        if c == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
                continue
            i += 1
            while i < n and text[i] != '"':
                if text[i] == "\\":
                    i += 1
                i += 1
            i += 1
            continue
        if c == "'":
            i += 1
            while i < n and text[i] != "'":
                if text[i] == "\\":
                    i += 1
                i += 1
            i += 1
            continue
        if is_angle and text.startswith("->", i):
            i += 2
            continue
        if c == open_ch:
            depth += 1
        elif c == close_ch:
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def _template_body(body: str) -> str:
    """字符串模板正文：仅保留 ${…} 表达式文本（递归剥离其内注释/字符串），其余置空。"""
    out = []
    i, n = 0, len(body)
    while i < n:
        if body.startswith("${", i):
            j = _match_delim(body, i + 1, "{", "}")
            if j < 0:
                j = n
            out.append(" " + strip_comments_and_strings(body[i + 2:j]) + " ")
            i = j + 1
        elif body[i] == "\n":
            out.append("\n")
            i += 1
        else:
            out.append(" ")
            i += 1
    return "".join(out)


def strip_comments_and_strings(src: str) -> str:
    """删除注释（//、嵌套 /* */、KDoc）、字符串与字符字面量内容，保留换行；保留 "${…}" 表达式。"""
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if c == "/" and src.startswith("//", i):
            j = src.find("\n", i)
            if j < 0:
                j = n
            out.append(" " * (j - i))
            i = j
        elif c == "/" and src.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if src.startswith("/*", j):
                    depth += 1
                    j += 2
                elif src.startswith("*/", j):
                    depth -= 1
                    j += 2
                else:
                    j += 1
            out.append(_blank(src[i:j]))
            i = j
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            if j < 0:
                body, j = src[i + 3:], n
            else:
                k = j + 3
                while k < n and src[k] == '"':
                    k += 1
                body, j = src[i + 3:k - 3], k
            out.append('"""' + _template_body(body) + '"""')
            i = j
        elif c == '"':
            j = i + 1
            while j < n and src[j] != '"':
                if src[j] == "\\":
                    j += 1
                j += 1
            j = min(j + 1, n)
            out.append('"' + _template_body(src[i + 1:j - 1]) + '"')
            i = j
        elif c == "'":
            j = i + 1
            while j < n and src[j] != "'":
                if src[j] == "\\":
                    j += 1
                j += 1
            j = min(j + 1, n)
            out.append(" " * (j - i))
            i = j
        else:
            out.append(c)
            i += 1
    return "".join(out)


def _depth_array(code: str, open_ch: str, close_ch: str) -> List[int]:
    """depths[p] = 处理到下标 p 之前的嵌套深度（p 处的括号本身不计入）。"""
    n = len(code)
    depths = [0] * (n + 1)
    d, last = 0, 0
    for m in re.finditer("[%s%s]" % (re.escape(open_ch), re.escape(close_ch)), code):
        s = m.start()
        depths[last:s + 1] = [d] * (s + 1 - last)
        d += 1 if m.group() == open_ch else -1
        last = s + 1
    depths[last:] = [d] * (n + 1 - last)
    return depths


_IDENT = r"(?:`[A-Za-z_]\w*`|[A-Za-z_]\w*)"
_IDENT_RE = re.compile(_IDENT)
_PACKAGE_LINE_RE = re.compile(
    r"(?<![\w.])package\s+(" + _IDENT + r"(?:\s*\.\s*" + _IDENT + r")*)"
)
_MODIFIER_WORDS = frozenset({
    "public", "internal", "private", "protected",
    "abstract", "open", "sealed", "data", "inner", "enum", "annotation", "value",
    "inline", "noinline", "crossinline", "suspend", "tailrec", "operator", "infix",
    "external", "override", "const", "lateinit", "expect", "actual",
})
_PKG_SEG_PAT = r"\s*\.\s*".join(r"`?" + re.escape(p) + r"`?" for p in ROOT_PKG.split("."))
_PKG_CHAIN_RE = re.compile(
    r"(?<![\w.])" + _PKG_SEG_PAT +
    r"(?:\s*\.\s*" + _IDENT + r")+"
)
_ROOT_PKG_MENTION_RE = re.compile(
    r"(?<![\w.])" + _PKG_SEG_PAT + r"(?!\w)"
)
_DAGGER_MODULE_FQN = "dagger.Module"
_COLLECT_WITH_LIFECYCLE_FQN = "androidx.lifecycle.compose.collectAsStateWithLifecycle"
_COLLECT_STATE_FQN = "androidx.compose.runtime.collectAsState"


class ImportStmt:
    __slots__ = ("fqn", "is_star", "alias", "start", "end")

    def __init__(self, fqn: str, is_star: bool, alias: Optional[str], start: int, end: int) -> None:
        self.fqn = fqn
        self.is_star = is_star
        self.alias = alias
        self.start = start
        self.end = end


class LocalDecl:
    __slots__ = ("name", "kw", "header_start", "header_end", "scope_start", "scope_end", "is_ext", "recv_type", "param_sig")

    def __init__(
        self,
        name: str,
        kw: str,
        header_start: int,
        header_end: int,
        scope_start: int,
        scope_end: int,
        is_ext: bool,
        recv_type: Optional[str],
        param_sig: Optional[Tuple[str, ...]],
    ) -> None:
        self.name = name
        self.kw = kw
        self.header_start = header_start
        self.header_end = header_end
        self.scope_start = scope_start
        self.scope_end = scope_end
        self.is_ext = is_ext
        self.recv_type = recv_type
        self.param_sig = param_sig


class ParsedFile:
    __slots__ = (
        "rel", "pkg", "stem", "code", "code_ni", "imports",
        "decls", "top_declared", "private_top_types", "top_decl_starts", "shadow_decls", "nested_type_scopes", "decl_spans",
        "brace", "paren", "parse_errors",
    )

    def __init__(
        self,
        rel: str,
        pkg: str,
        stem: str,
        code: str,
        code_ni: str,
        imports: List[ImportStmt],
        decls: List[Tuple[str, int, int, bool, Optional[str], Optional[Tuple[str, ...]], str]],
        top_declared: Set[str],
        private_top_types: Set[str],
        top_decl_starts: List[int],
        shadow_decls: Dict[str, List[LocalDecl]],
        nested_type_scopes: Dict[str, List[Tuple[int, int]]],
        decl_spans: List[Tuple[int, int]],
        brace: List[int],
        paren: List[int],
        parse_errors: List[str],
    ) -> None:
        self.rel = rel          # 相对源码根的路径，如 browser/BrowserScreen.kt
        self.pkg = pkg          # 相对 ROOT_PKG 的包名，根包为 ""
        self.stem = stem        # 文件名去扩展名
        self.code = code        # 去注释/字符串后的代码（含 import，package 行已置空）
        self.code_ni = code_ni  # 同上，但 import 语句也已置空
        self.imports = imports
        self.decls = decls      # 公开/internal 顶层声明 (name, start, end, is_ext, recv_type, param_sig, kw)
        self.top_declared = top_declared  # 含 private 在内的顶层声明名
        self.private_top_types = private_top_types  # 本文件顶层 private class/object/interface/typealias 声明名
        self.top_decl_starts = top_decl_starts  # 含 private 在内的全部顶层声明起始偏移
        self.shadow_decls = shadow_decls  # 局部与类成员声明，用于作用域+接收者+签名遮蔽判定及函数体提取
        self.nested_type_scopes = nested_type_scopes  # 嵌套类型声明名 → 所属闭合花括号区间 (scope_start, scope_end)
        self.decl_spans = decl_spans      # 仅符号标识符本身区间，绝不掩码接收者/参数/返回类型
        self.brace = brace
        self.paren = paren
        self.parse_errors = parse_errors

    @property
    def declared(self) -> Set[str]:
        return {d[0] for d in self.decls}


def _norm_ident(tok: str) -> str:
    return tok.strip("`")


def _norm_chain(raw: str) -> str:
    return ".".join(_norm_ident(part) for part in re.split(r"\s*\.\s*", raw.strip()) if part)


def _skip_ws(text: str, pos: int) -> int:
    n = len(text)
    while pos < n and text[pos].isspace():
        pos += 1
    return pos


def _skip_balanced(text: str, pos: int, open_ch: str, close_ch: str) -> int:
    end = _match_delim(text, pos, open_ch, close_ch)
    return len(text) if end < 0 else end + 1


def _parse_imports(code: str, brace: List[int], paren: List[int]) -> Tuple[List[ImportStmt], str, List[str]]:
    imports: List[ImportStmt] = []
    errors: List[str] = []
    chars = list(code)
    n = len(code)
    for m in re.finditer(r"(?<![\w.])import(?=\s)", code):
        s = m.start()
        if brace[s] or paren[s]:
            continue
        i = _skip_ws(code, m.end())
        m_id = _IDENT_RE.match(code, i)
        if not m_id:
            errors.append("无法解析 import 语句起始处 (offset %d)" % s)
            continue
        parts = [_norm_ident(m_id.group())]
        i = m_id.end()
        is_star = False
        while i < n:
            j = _skip_ws(code, i)
            if j < n and code[j] == ".":
                k = _skip_ws(code, j + 1)
                if k < n and code[k] == "*":
                    is_star = True
                    i = k + 1
                    break
                m_seg = _IDENT_RE.match(code, k)
                if not m_seg:
                    errors.append("无法解析 import 点号后片段: %s" % code[s:min(n, k + 24)].strip())
                    i = k
                    break
                parts.append(_norm_ident(m_seg.group()))
                i = m_seg.end()
            else:
                break
        alias: Optional[str] = None
        if not is_star:
            m_as = re.match(r"\s+as\s+(" + _IDENT + r")", code[i:])
            if m_as:
                alias = _norm_ident(m_as.group(1))
                i += m_as.end()
        if i < n and code[i] == ";":
            i += 1
        imports.append(ImportStmt(".".join(parts), is_star, alias, s, i))
        for idx in range(s, i):
            if chars[idx] != "\n":
                chars[idx] = " "
    return imports, "".join(chars), errors


def _match_delim_rev(text: str, close_idx: int, open_ch: str, close_ch: str) -> int:
    d = 0
    j = close_idx
    is_angle = (open_ch == "<" and close_ch == ">")
    while j >= 0:
        if is_angle and j > 0 and text[j - 1:j + 1] == "->":
            j -= 2
            continue
        if text[j] == close_ch:
            d += 1
        elif text[j] == open_ch:
            d -= 1
            if d == 0:
                return j
        j -= 1
    return -1


def _has_private_modifier(code_ni: str, start: int) -> bool:
    """在顶层声明关键词前反向扫描修饰符与注解（含 @[...]、@pkg.Ann、@target:Ann、@Ann<T>），判断是否为 file-private。"""
    i = start
    while i > 0:
        while i > 0 and code_ni[i - 1].isspace():
            i -= 1
        if i == 0:
            break
        ch = code_ni[i - 1]
        if ch == ")":
            op = _match_delim_rev(code_ni, i - 1, "(", ")")
            if op < 0:
                break
            i = op
            continue
        if ch == "]":
            op = _match_delim_rev(code_ni, i - 1, "[", "]")
            if op < 0:
                break
            i = op
            j = i
            while j > 0 and code_ni[j - 1].isspace():
                j -= 1
            if j > 0 and code_ni[j - 1] == ":":
                j -= 1
                while j > 0 and code_ni[j - 1].isspace():
                    j -= 1
                while j > 0 and (code_ni[j - 1].isalnum() or code_ni[j - 1] in ("_", "`")):
                    j -= 1
            if j > 0 and code_ni[j - 1] == "@":
                i = j - 1
                continue
            break
        if ch == ">":
            op = _match_delim_rev(code_ni, i - 1, "<", ">")
            if op < 0:
                break
            i = op
            continue
        if ch.isalnum() or ch in ("_", "`"):
            # 读取可能含点号与 `@[target:]` 的连续注解或单个修饰符
            j = i - 1
            while j >= 0 and (code_ni[j].isalnum() or code_ni[j] in ("_", "`")):
                j -= 1
            word = code_ni[j + 1:i]
            k = j
            saw_dot_or_colon = False
            while k >= 0:
                while k >= 0 and code_ni[k].isspace():
                    k -= 1
                if k >= 0 and code_ni[k] in (".", ":"):
                    saw_dot_or_colon = True
                    k -= 1
                    while k >= 0 and code_ni[k].isspace():
                        k -= 1
                    while k >= 0 and (code_ni[k].isalnum() or code_ni[k] in ("_", "`")):
                        k -= 1
                    continue
                break
            if k >= 0 and code_ni[k] == "@":
                i = k
                continue
            if not saw_dot_or_colon:
                if word == "private":
                    return True
                if word in _MODIFIER_WORDS:
                    i = j + 1
                    continue
            break
        break
    return False


_KOTLIN_DEFAULT_TYPES = frozenset({
    "Any", "Boolean", "Byte", "Char", "Double", "Float", "Int", "Long", "Nothing", "Short",
    "String", "Unit", "Array", "IntArray", "LongArray", "BooleanArray", "ByteArray",
    "CharArray", "DoubleArray", "FloatArray", "ShortArray", "Throwable",
})
_KOTLIN_COLLECTION_TYPES = frozenset({
    "List", "MutableList", "Set", "MutableSet", "Map", "MutableMap", "Collection",
    "MutableCollection", "Iterable", "MutableIterable", "Sequence", "Pair", "Triple",
})


def _build_import_map(imports: List[ImportStmt]) -> Dict[str, str]:
    imap: Dict[str, str] = {}
    for imp in imports:
        if not imp.is_star and "." in imp.fqn:
            local = imp.alias or imp.fqn.rsplit(".", 1)[-1]
            imap[local] = imp.fqn
    return imap


def _strip_leading_type_annotations(s: str) -> str:
    i, n = 0, len(s)
    out: List[str] = []
    chain_pat = re.compile(_IDENT + r"(?:\s*\.\s*" + _IDENT + r")*")
    while i < n:
        if s[i] == "@":
            i = _skip_ws(s, i + 1)
            m_tgt = re.match(r"([A-Za-z_]\w*)\s*:", s[i:])
            if m_tgt:
                i = _skip_ws(s, i + m_tgt.end())
            if i < n and s[i] == "[":
                i = _skip_balanced(s, i, "[", "]")
                continue
            m_ch = chain_pat.match(s, i)
            if m_ch:
                i = _skip_ws(s, m_ch.end())
            if i < n and s[i] == "<":
                i = _skip_ws(s, _skip_balanced(s, i, "<", ">"))
            if i < n and s[i] == "(":
                i = _skip_balanced(s, i, "(", ")")
            continue
        out.append(s[i])
        i += 1
    return "".join(out).strip()


_STDLIB_STAR_PREFIXES = (
    "java.", "javax.", "kotlin.",
    "kotlinx.coroutines.", "kotlinx.serialization.", "kotlinx.collections.immutable.", "kotlinx.datetime.",
    "android.", "androidx.",
)
_EXPLICIT_QUAL_PREFIXES = ("java.", "javax.", "kotlin.", "kotlinx.", "android.", "androidx.", ROOT_PKG + ".")


def _normalize_type_expr(raw: str, rel: str, import_map: Dict[str, str]) -> Optional[str]:
    """保留 `?`、完整限定名/导入别名展开、泛型与函数类型地规范化类型签名；按文件区分星号导入与未显式导入名。"""
    body = _strip_leading_type_annotations(raw.strip())
    if not body:
        return None
    chain_pat = re.compile(_IDENT + r"(?:\s*\.\s*" + _IDENT + r")*")
    out: List[str] = []
    pos, m_len = 0, len(body)
    while pos < m_len:
        ch = body[pos]
        if ch.isspace():
            pos += 1
            continue
        if body.startswith("->", pos):
            out.append("->")
            pos += 2
            continue
        if ch in ("?", "<", ">", "(", ")", ",", "*", ":"):
            out.append(ch)
            pos += 1
            continue
        m_id = chain_pat.match(body, pos)
        if m_id:
            chain = _norm_chain(m_id.group())
            if chain in ("in", "out", "suspend"):
                out.append(chain + " ")
            elif "." in chain:
                head, rest = chain.split(".", 1)
                if head in import_map:
                    out.append(import_map[head] + "." + rest)
                elif chain.startswith(_EXPLICIT_QUAL_PREFIXES):
                    out.append(chain)
                elif head and head[0].islower():
                    # 小写首段外部包限定名（如 dagger.Lazy）：若本文件/同包无同名声明且无星号导入再消解为 chain，否则标为未消解
                    out.append("extpkg:%s:%s" % (rel, chain))
                else:
                    # 大写首段且无显式 import（如不同星号导入下的 Outer.State）：标为待定，仅当确认同包声明且无星号时消解
                    out.append("unresolved:%s:%s" % (rel, chain))
            elif chain in import_map:
                out.append(import_map[chain])
            elif chain in _KOTLIN_DEFAULT_TYPES:
                out.append("kotlin." + chain)
            elif chain in _KOTLIN_COLLECTION_TYPES:
                out.append("kotlin.collections." + chain)
            else:
                out.append("unresolved:%s:%s" % (rel, chain))
            pos = m_id.end()
            continue
        return None
    res = "".join(out).strip()
    return res or None


def _looks_like_default_generic(inner: str, lt_idx: int) -> int:
    """在默认值表达式里探测 `<...>` 是否为合法泛型实参（标识符前置、无顶层 `:=/;` 且闭合后不接字母数字），否则视为比较 `<`。"""
    b = lt_idx - 1
    while b >= 0 and inner[b].isspace():
        b -= 1
    if b < 0 or not (inner[b].isalnum() or inner[b] in ("_", "`")):
        return -1
    close = _match_delim(inner, lt_idx, "<", ">")
    if close < 0:
        return -1
    segment = inner[lt_idx + 1:close]
    if not re.match(r"^[A-Za-z0-9_.,?:*<>() \t\r\n`@\->]+$", segment):
        return -1
    paren_d = brack_d = brace_d = 0
    for ch in segment:
        if ch == "(":
            paren_d += 1
        elif ch == ")":
            paren_d = max(0, paren_d - 1)
        elif ch == "[":
            brack_d += 1
        elif ch == "]":
            brack_d = max(0, brack_d - 1)
        elif ch == "{":
            brace_d += 1
        elif ch == "}":
            brace_d = max(0, brace_d - 1)
        elif ch in ("=", ":", ";") and paren_d == brack_d == brace_d == 0:
            return -1
    after = _skip_ws(inner, close + 1)
    if after >= len(inner) or inner[after] in ("(", "{", ".", ":", "?", ",", ")"):
        return close
    return -1


def _split_params_list(inner: str) -> Optional[List[str]]:
    """按参数边界 `,` 拆分形参表：支持类型里的 `<A, B>`，且默认值中的 `1 < 2` 不吞掉后续逗号。"""
    parts: List[str] = []
    paren_d = angle_d = brack_d = brace_d = 0
    in_default = False
    start = 0
    i, n = 0, len(inner)
    while i < n:
        c = inner[i]
        if inner.startswith("->", i):
            i += 2
            continue
        if c == "(":
            paren_d += 1
        elif c == ")":
            paren_d = max(0, paren_d - 1)
        elif c == "[":
            brack_d += 1
        elif c == "]":
            brack_d = max(0, brack_d - 1)
        elif c == "{":
            brace_d += 1
        elif c == "}":
            brace_d = max(0, brace_d - 1)
        elif c == "<":
            if in_default:
                if paren_d == brack_d == brace_d == 0:
                    g_close = _looks_like_default_generic(inner, i)
                    if g_close > i:
                        i = g_close + 1
                        continue
            else:
                angle_d += 1
        elif c == ">" and not in_default:
            angle_d = max(0, angle_d - 1)
        elif c == "=" and paren_d == angle_d == brack_d == brace_d == 0:
            in_default = True
        elif c == "," and paren_d == angle_d == brack_d == brace_d == 0:
            parts.append(inner[start:i])
            start = i + 1
            in_default = False
        i += 1
    if paren_d or angle_d or brack_d or brace_d:
        return None
    parts.append(inner[start:])
    return parts


def _split_top_level(text: str, sep: str) -> List[str]:
    parts: List[str] = []
    paren_d = angle_d = brack_d = brace_d = 0
    start = 0
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith("->", i):
            i += 2
            continue
        if c == "(":
            paren_d += 1
        elif c == ")":
            paren_d = max(0, paren_d - 1)
        elif c == "<":
            angle_d += 1
        elif c == ">":
            angle_d = max(0, angle_d - 1)
        elif c == "[":
            brack_d += 1
        elif c == "]":
            brack_d = max(0, brack_d - 1)
        elif c == "{":
            brace_d += 1
        elif c == "}":
            brace_d = max(0, brace_d - 1)
        elif c == sep and paren_d == angle_d == brack_d == brace_d == 0:
            parts.append(text[start:i])
            start = i + 1
        i += 1
    parts.append(text[start:])
    return parts


def _parse_param_sig(
    code_ni: str, open_paren: int, rel: str, import_map: Dict[str, str]
) -> Optional[Tuple[str, ...]]:
    close = _match_delim(code_ni, open_paren, "(", ")")
    if close < 0:
        return None
    inner = code_ni[open_paren + 1:close].strip()
    if not inner:
        return ()
    items = _split_params_list(inner)
    if items is None:
        return None
    res: List[str] = []
    for item in items:
        p = _strip_leading_type_annotations(item.strip())
        if not p:
            continue
        # 形参形如 `name : Type = default`；只取顶层 `=` 左侧（允许 `=` 右侧存在 `<`）
        eq_idx = -1
        pd = ad = bd = cd = 0
        for idx, ch in enumerate(p):
            if p.startswith("->", idx):
                continue
            if ch == "(":
                pd += 1
            elif ch == ")":
                pd = max(0, pd - 1)
            elif ch == "<":
                ad += 1
            elif ch == ">":
                if idx == 0 or p[idx - 1] != "-":
                    ad = max(0, ad - 1)
            elif ch == "[":
                bd += 1
            elif ch == "]":
                bd = max(0, bd - 1)
            elif ch == "{":
                cd += 1
            elif ch == "}":
                cd = max(0, cd - 1)
            elif ch == "=" and pd == ad == bd == cd == 0:
                eq_idx = idx
                break
        decl_head = (p[:eq_idx] if eq_idx >= 0 else p).strip()
        is_vararg = False
        while True:
            m_mod = re.match(r"^(vararg|noinline|crossinline|val|var)\s+", decl_head)
            if not m_mod:
                break
            if m_mod.group(1) == "vararg":
                is_vararg = True
            decl_head = decl_head[m_mod.end():].strip()
        colon_parts = _split_top_level(decl_head, ":")
        if len(colon_parts) < 2:
            return None
        type_str = ":".join(colon_parts[1:]).strip()
        norm_t = _normalize_type_expr(type_str, rel, import_map)
        if norm_t is None:
            return None
        res.append(("vararg " + norm_t) if is_vararg else norm_t)
    return tuple(res)


def _enclosing_scope(code_ni: str, pos: int, brace: List[int]) -> Tuple[int, int]:
    d = brace[pos]
    if d <= 0:
        return (0, len(code_ni))
    i = pos - 1
    while i >= 0:
        if code_ni[i] == "{" and brace[i] == d - 1:
            close = _match_delim(code_ni, i, "{", "}")
            return (i, (close + 1) if close >= 0 else len(code_ni))
        i -= 1
    return (0, len(code_ni))


def _scan_decls(
    code_ni: str, rel: str, import_map: Dict[str, str], brace: List[int], paren: List[int]
) -> Tuple[
    List[Tuple[str, int, int, bool, Optional[str], Optional[Tuple[str, ...]], str]],
    Set[str],
    Set[str],
    List[int],
    Dict[str, List[LocalDecl]],
    Dict[str, List[Tuple[int, int]]],
    List[Tuple[int, int]],
]:
    """提取顶层声明、局部/类成员遮蔽声明（含接收者与形参签名）、嵌套类型作用域与仅标识符合本身区间 `decl_spans`。"""
    decls: List[Tuple[str, int, int, bool, Optional[str], Optional[Tuple[str, ...]], str]] = []
    top_declared: Set[str] = set()
    private_top_types: Set[str] = set()
    top_decl_starts: List[int] = []
    shadow_decls: Dict[str, List[LocalDecl]] = defaultdict(list)
    nested_type_scopes: Dict[str, List[Tuple[int, int]]] = defaultdict(list)
    decl_spans: List[Tuple[int, int]] = []
    kw_pat = re.compile(r"(?<![\w.:])(?:class|object|interface|typealias|fun|val|var)(?!\w)")
    n = len(code_ni)
    pos = 0
    while pos < n:
        m = kw_pat.search(code_ni, pos)
        if not m:
            break
        s = m.start()
        kw = m.group()
        pos = m.end()
        if paren[s]:
            continue
        is_top = (brace[s] == 0)
        if not is_top and kw not in ("fun", "val", "var"):
            # 记录嵌套类型声明及其所在闭合花括号区间，用于区分嵌套 `object dagger` 与同包/外部同名类型
            if kw in ("class", "object", "interface", "typealias"):
                i = _skip_ws(code_ni, m.end())
                if kw == "object" and i < n and code_ni[i] == ":":
                    continue
                m_id = _IDENT_RE.match(code_ni, i)
                if m_id:
                    ok = True
                    if kw == "typealias":
                        after = _skip_ws(code_ni, m_id.end())
                        ok = after < n and code_ni[after] in ("<", "=")
                    if ok:
                        nested_type_scopes[_norm_ident(m_id.group())].append(_enclosing_scope(code_ni, s, brace))
            continue
        if kw == "fun":
            j = _skip_ws(code_ni, m.end())
            if code_ni.startswith("interface", j) and (j + 9 == n or not code_ni[j + 9].isalnum()):
                continue
        is_private = _has_private_modifier(code_ni, s) if is_top else False
        name: Optional[str] = None
        name_start = s
        end = m.end()
        is_ext = False
        recv_type: Optional[str] = None
        param_sig: Optional[Tuple[str, ...]] = None

        if kw in ("class", "object", "interface"):
            i = _skip_ws(code_ni, m.end())
            if kw == "object" and i < n and code_ni[i] == ":":
                continue
            m_id = _IDENT_RE.match(code_ni, i)
            if m_id:
                name = _norm_ident(m_id.group())
                name_start, end = m_id.start(), m_id.end()
        elif kw == "typealias":
            i = _skip_ws(code_ni, m.end())
            m_id = _IDENT_RE.match(code_ni, i)
            if m_id:
                after = _skip_ws(code_ni, m_id.end())
                if after < n and code_ni[after] in ("<", "="):
                    name = _norm_ident(m_id.group())
                    name_start, end = m_id.start(), m_id.end()
        elif kw == "fun":
            i = _skip_ws(code_ni, m.end())
            if i < n and code_ni[i] == "<":
                i = _skip_ws(code_ni, _skip_balanced(code_ni, i, "<", ">"))
            sig_start = i
            last_ident: Optional[Tuple[str, int, int, bool, int]] = None
            saw_dot = False
            dot_pos = -1
            while i < n:
                ch = code_ni[i]
                if ch.isspace():
                    i += 1
                    continue
                if ch == "(":
                    if last_ident is None:
                        i = _skip_balanced(code_ni, i, "(", ")")
                        saw_dot = False
                        continue
                    name, name_start, end, is_ext, dp = last_ident
                    if is_ext and dp >= sig_start:
                        recv_type = _normalize_type_expr(code_ni[sig_start:dp], rel, import_map)
                    param_sig = _parse_param_sig(code_ni, i, rel, import_map)
                    break
                if ch in ("{", "=", ";"):
                    break
                if ch == "<":
                    i = _skip_balanced(code_ni, i, "<", ">")
                    continue
                if ch == ".":
                    saw_dot = True
                    dot_pos = i
                    i += 1
                    continue
                m_id = _IDENT_RE.match(code_ni, i)
                if m_id:
                    last_ident = (_norm_ident(m_id.group()), m_id.start(), m_id.end(), saw_dot, dot_pos)
                    saw_dot = False
                    i = m_id.end()
                    continue
                if ch in ("?", "*", ":", "-", ">"):
                    i += 1
                    continue
                break
        else:  # val / var
            i = _skip_ws(code_ni, m.end())
            if i < n and code_ni[i] == "(":
                continue
            if i < n and code_ni[i] == "<":
                i = _skip_ws(code_ni, _skip_balanced(code_ni, i, "<", ">"))
            sig_start = i
            last_ident = None
            saw_dot = False
            dot_pos = -1
            while i < n:
                ch = code_ni[i]
                if ch.isspace():
                    i += 1
                    continue
                if ch in (":", "=", ";", "{"):
                    if last_ident is not None:
                        name, name_start, end, is_ext, dp = last_ident
                        if is_ext and dp >= sig_start:
                            recv_type = _normalize_type_expr(code_ni[sig_start:dp], rel, import_map)
                    break
                if code_ni.startswith("by", i) or code_ni.startswith("get", i):
                    kw_len = 2 if code_ni[i] == "b" else 3
                    nxt_ch = code_ni[i + kw_len] if i + kw_len < n else ""
                    if not nxt_ch.isalnum() and nxt_ch != "_" and last_ident is not None:
                        name, name_start, end, is_ext, dp = last_ident
                        if is_ext and dp >= sig_start:
                            recv_type = _normalize_type_expr(code_ni[sig_start:dp], rel, import_map)
                        break
                if ch == "<":
                    i = _skip_balanced(code_ni, i, "<", ">")
                    continue
                if ch == "(":
                    i = _skip_balanced(code_ni, i, "(", ")")
                    saw_dot = False
                    continue
                if ch == ".":
                    saw_dot = True
                    dot_pos = i
                    i += 1
                    continue
                m_id = _IDENT_RE.match(code_ni, i)
                if m_id:
                    last_ident = (_norm_ident(m_id.group()), m_id.start(), m_id.end(), saw_dot, dot_pos)
                    saw_dot = False
                    i = m_id.end()
                    continue
                if ch in ("?", "*", ":", "-", ">"):
                    i += 1
                    continue
                break

        if name:
            scope_start, scope_end = (0, n) if is_top else _enclosing_scope(code_ni, s, brace)
            shadow_decls[name].append(
                LocalDecl(name, kw, s, end, scope_start, scope_end, is_ext, recv_type, param_sig)
            )
            # 仅掩码被声明的符号名本身，绝不掩码接收者、泛型约束、参数或返回类型
            decl_spans.append((name_start, end))
            if is_top:
                top_declared.add(name)
                top_decl_starts.append(s)
                if is_private and kw in ("class", "object", "interface", "typealias"):
                    private_top_types.add(name)
                if not is_private:
                    decls.append((name, s, end, is_ext, recv_type, param_sig, kw))
            pos = max(pos, end)
    decls.sort(key=lambda d: d[1])
    top_decl_starts.sort()
    return decls, top_declared, private_top_types, top_decl_starts, shadow_decls, nested_type_scopes, decl_spans


def parse_file(rel: str, src: str) -> ParsedFile:
    code = strip_comments_and_strings(src)
    brace = _depth_array(code, "{", "}")
    paren = _depth_array(code, "(", ")")
    expected_rel_pkg = rel.rsplit("/", 1)[0].replace("/", ".") if "/" in rel else ""
    expected_full_pkg = ROOT_PKG + ("." + expected_rel_pkg if expected_rel_pkg else "")
    parse_errors: List[str] = []

    pkg = expected_rel_pkg
    pkg_match = None
    for m in _PACKAGE_LINE_RE.finditer(code):
        if brace[m.start()] == 0 and paren[m.start()] == 0:
            pkg_match = m
            break
    if pkg_match is None:
        parse_errors.append("缺少 package 声明（期望 %s）" % expected_full_pkg)
    else:
        declared_full_pkg = _norm_chain(pkg_match.group(1))
        if declared_full_pkg != expected_full_pkg:
            parse_errors.append("package 声明 %s 与路径 %s 不一致" % (declared_full_pkg, expected_full_pkg))
        if declared_full_pkg == ROOT_PKG:
            pkg = ""
        elif declared_full_pkg.startswith(ROOT_PKG + "."):
            pkg = declared_full_pkg[len(ROOT_PKG) + 1:]
        code = code[:pkg_match.start()] + _blank(pkg_match.group()) + code[pkg_match.end():]

    imports, code_ni, imp_errors = _parse_imports(code, brace, paren)
    parse_errors.extend(imp_errors)
    import_map = _build_import_map(imports)
    decls, top_declared, private_top_types, top_decl_starts, shadow_decls, nested_type_scopes, decl_spans = _scan_decls(
        code_ni, rel, import_map, brace, paren
    )
    stem = rel.rsplit("/", 1)[-1][:-3]
    return ParsedFile(
        rel, pkg, stem, code, code_ni, imports, decls,
        top_declared, private_top_types, top_decl_starts, shadow_decls, nested_type_scopes, decl_spans, brace, paren, parse_errors,
    )


def function_bodies(pf: ParsedFile, fn_name: str) -> List[str]:
    """返回所有顶层 fun <fn_name>(…) 的函数体（原生支持反引号、嵌套泛型与重载，绝不吞入后续 private 声明）。"""
    bodies: List[str] = []
    code_ni = pf.code_ni
    for ld in pf.shadow_decls.get(fn_name, ()):
        if ld.scope_start != 0 or ld.kw != "fun":
            continue
        p = ld.header_end
        while p < len(code_ni) and code_ni[p] != "(":
            p += 1
        if p >= len(code_ni):
            continue
        close = _match_delim(code_ni, p, "(", ")")
        if close < 0:
            continue
        nxt = next((st for st in pf.top_decl_starts if st > ld.header_end), len(code_ni))
        i = close + 1
        while i < nxt:
            c = code_ni[i]
            if c == "(":
                end_p = _match_delim(code_ni, i, "(", ")")
                if end_p < 0:
                    break
                i = end_p + 1
                continue
            if c == "{":
                end = _match_delim(code_ni, i, "{", "}")
                bodies.append(code_ni[i:end + 1] if end >= 0 else code_ni[i:])
                break
            if c == "=" and not code_ni.startswith("==", i):
                bodies.append(code_ni[i:nxt])
                break
            i += 1
    return bodies


# ----------------------------------------------------------------------------
# 扫描
# ----------------------------------------------------------------------------

def _resolve_fqn(
    text: str, packages: Set[str], symbols: Dict[str, Dict[str, List[Tuple[str, bool, Optional[str], Optional[Tuple[str, ...]], str]]]]
) -> Optional[Tuple[str, str]]:
    segs = text[len(ROOT_PKG) + 1:].split(".")
    if not segs or not segs[0]:
        return None
    if ".".join(segs) in packages:
        return None  # 恰好是包名，不是符号
    best = None
    for k in range(0, len(segs)):
        prefix = ".".join(segs[:k])
        if prefix in packages and segs[k] in symbols.get(prefix, {}):
            best = (prefix, segs[k])
    if best:
        return best
    for k in range(len(segs) - 1, -1, -1):
        prefix = ".".join(segs[:k])
        if prefix in packages:
            return (prefix, segs[k])
    return None


def _mask_spans(text: str, spans: List[Tuple[int, int]]) -> str:
    if not spans:
        return text
    chars = list(text)
    for s, e in spans:
        for i in range(max(0, s), min(len(chars), e)):
            if chars[i] != "\n":
                chars[i] = " "
    return "".join(chars)


def _match_delim_backwards(text: str, close_idx: int, open_ch: str, close_ch: str) -> int:
    depth = 0
    i = close_idx
    while i >= 0:
        c = text[i]
        if c == close_ch:
            depth += 1
        elif c == open_ch:
            depth -= 1
            if depth == 0:
                return i
        i -= 1
    return -1


def _expr_callee_chain_before_dot(text: str, dot_idx: int) -> Optional[str]:
    """从 `.ext(...)` 前 提取直接构造/对象接收者链（如 `dagger.Lazy<String>()` → `dagger.Lazy`）。"""
    j = dot_idx - 1
    while j >= 0 and text[j].isspace():
        j -= 1
    if j < 0:
        return None
    if text[j] == ")":
        open_p = _match_delim_backwards(text, j, "(", ")")
        if open_p < 0:
            return None
        j = open_p - 1
        while j >= 0 and text[j].isspace():
            j -= 1
        if j < 0:
            return None
    if text[j] == ">":
        open_a = _match_delim_backwards(text, j, "<", ">")
        if open_a < 0:
            return None
        j = open_a - 1
        while j >= 0 and text[j].isspace():
            j -= 1
        if j < 0:
            return None
    segs: List[str] = []
    while j >= 0:
        if text[j] == "`":
            k = j - 1
            while k >= 0 and text[k] != "`":
                k -= 1
            if k < 0:
                return None
            segs.append(text[k + 1:j])
            j = k - 1
        elif text[j].isalnum() or text[j] == "_":
            k = j
            while k >= 0 and (text[k].isalnum() or text[k] == "_"):
                k -= 1
            segs.append(text[k + 1:j + 1])
            j = k
        else:
            break
        while j >= 0 and text[j].isspace():
            j -= 1
        if j >= 0 and text[j] == ".":
            j -= 1
            while j >= 0 and text[j].isspace():
                j -= 1
            continue
        break
    if not segs:
        return None
    while j >= 0 and text[j].isspace():
        j -= 1
    if j >= 0 and text[j] == ".":
        return None
    return ".".join(reversed(segs))


def _local_recv_base_chain(recv_type: Optional[str]) -> Optional[str]:
    if not recv_type:
        return None
    if recv_type.startswith("fileprivate:"):
        rest = recv_type.split(":", 2)[2]
    elif recv_type.startswith("scoped:"):
        rest = recv_type.split(":", 3)[3]
    else:
        return None
    return rest.split("<", 1)[0].rstrip("?").strip() or None


def _extract_binding_names(chunk: str) -> Set[str]:
    """从参数表或解构/lambda 形参片段 `(a, b: T)` 中提取绑定变量名。"""
    names: Set[str] = set()
    for part in _split_top_level(chunk, ","):
        item = part.strip()
        while True:
            m_mod = re.match(
                r"^(vararg|noinline|crossinline|val|var|private|internal|protected|public|override)\s+",
                item,
            )
            if not m_mod:
                break
            item = item[m_mod.end():].strip()
        item = _strip_leading_type_annotations(item)
        lhs = _split_top_level(_split_top_level(item, "=")[0], ":")[0].strip()
        if lhs.startswith("(") and _match_delim(lhs, 0, "(", ")") == len(lhs) - 1:
            names.update(_extract_binding_names(lhs[1:-1]))
        elif re.fullmatch(_IDENT, lhs):
            names.add(_norm_ident(lhs))
    return names


_CONT_SUFFIX_WORD_RE = re.compile(r"(?:else|in|as|is|throw|return)$")
_CONT_PREFIX_WORD_RE = re.compile(r"^(?:else|catch|finally|where)\b")
_PARAM_MOD_RE = re.compile(
    r"^(vararg|noinline|crossinline|val|var|private|internal|protected|public|override|open|final|actual|expect)\s+"
)


def _scan_expr_stmt_end(code_ni: str, expr_start: int, limit: int) -> int:
    """计算初始化表达式或表达式体 `=` 右侧在同深度的语句结束位置，避免 `fun local(...) = 1` 与 `val x = x.f()` 泄漏。"""
    end_lim = min(limit, len(code_ni))
    i = _skip_ws(code_ni, expr_start)
    b_d = p_d = sq_d = 0
    while i < end_lim:
        c = code_ni[i]
        if c == "{":
            b_d += 1
        elif c == "}":
            if b_d == 0 and p_d == 0 and sq_d == 0:
                return i
            b_d = max(0, b_d - 1)
        elif c == "(":
            p_d += 1
        elif c == ")":
            p_d = max(0, p_d - 1)
        elif c == "[":
            sq_d += 1
        elif c == "]":
            sq_d = max(0, sq_d - 1)
        elif b_d == 0 and p_d == 0 and sq_d == 0:
            if c == ";":
                return i
            if c == "\n":
                # 检查换行前最后一个非空 token 是否为续行后缀，或下一行首 token 是否为续行前缀
                k = i - 1
                while k >= expr_start and code_ni[k].isspace():
                    k -= 1
                before = code_ni[expr_start:k + 1]
                prev_cont = False
                if k >= expr_start:
                    ch_b = code_ni[k]
                    if ch_b in (".", "=", "*", "/", "%", ",", ":", "<", "?"):
                        prev_cont = True
                    elif ch_b in ("+", "-") and not before.endswith(("++", "--")):
                        prev_cont = True
                    elif ch_b == ")":
                        open_bp = _match_delim_backwards(code_ni, k, "(", ")")
                        if open_bp >= expr_start:
                            if re.search(r"\b(?:if|when|while|catch|for)\s*$", code_ni[expr_start:open_bp]):
                                prev_cont = True
                    elif before.endswith(("?.", "::", "&&", "||", "?:", "->")):
                        prev_cont = True
                    elif re.search(r"\b(?:else|try|finally|in|as|is|throw|return)$", before):
                        prev_cont = True
                nxt = _skip_ws(code_ni, i + 1)
                after = code_ni[nxt:end_lim]
                next_cont = False
                if nxt < end_lim:
                    if after[0] in (".", "{", "*", "/", "%"):
                        next_cont = True
                    elif after[0] in ("+", "-") and not after.startswith(("++", "--")):
                        next_cont = True
                    elif after.startswith(("?.", "::", "&&", "||", "?:")) or _CONT_PREFIX_WORD_RE.match(after):
                        next_cont = True
                if not prev_cont and not next_cont:
                    return i
        i += 1
    return end_lim


def _param_names_from_paren(text: str, open_p: int, close_p: int) -> Set[str]:
    parts = _split_params_list(text[open_p + 1:close_p])
    if not parts:
        return set()
    names: Set[str] = set()
    for p in parts:
        names.update(_extract_binding_names(p))
    return names


def _split_primary_ctor_params(text: str, open_p: int, close_p: int) -> Tuple[Set[str], Set[str]]:
    """区分主构造参数中的 `val`/`var` 属性参数（全类可见）与普通构造参数（仅类头/init/成员初始化器可见）。"""
    parts = _split_params_list(text[open_p + 1:close_p])
    if not parts:
        return set(), set()
    prop_params: Set[str] = set()
    ctor_only_params: Set[str] = set()
    for p in parts:
        item = _split_top_level(p, "=")[0].strip()
        is_prop = False
        while True:
            item = _strip_leading_type_annotations(item)
            m_mod = _PARAM_MOD_RE.match(item)
            if not m_mod:
                break
            if m_mod.group(1) in ("val", "var"):
                is_prop = True
            item = item[m_mod.end():].strip()
        lhs = _split_top_level(item, ":")[0].strip()
        if re.fullmatch(_IDENT, lhs):
            name = _norm_ident(lhs)
            if is_prop:
                prop_params.add(name)
            else:
                ctor_only_params.add(name)
    return prop_params, ctor_only_params


def _split_params_with_spans(text: str, open_p: int, close_p: int) -> Optional[List[Tuple[int, int, str]]]:
    inner = text[open_p + 1:close_p]
    parts = _split_params_list(inner)
    if parts is None:
        return None
    spans: List[Tuple[int, int, str]] = []
    cur = open_p + 1
    for p in parts:
        end_p = cur + len(p)
        spans.append((cur, end_p, p))
        cur = end_p + 1
    return spans


def _first_paren_after_fun_header(code_ni: str, fun_end: int, limit: int) -> Optional[Tuple[int, int]]:
    k = _skip_ws(code_ni, fun_end)
    if k < limit and code_ni[k] == "<":
        k = _skip_balanced(code_ni, k, "<", ">")
    while k < limit:
        if code_ni[k] == "<":
            k = _skip_balanced(code_ni, k, "<", ">")
            continue
        if code_ni[k] == "(":
            close_p = _match_delim(code_ni, k, "(", ")")
            if close_p < 0 or close_p >= limit:
                return None
            after_p = _skip_ws(code_ni, close_p + 1)
            if after_p < limit and code_ni[after_p] == ".":
                k = after_p + 1
                continue
            return (k, close_p)
        k += 1
    return None


def _skip_annotation_at(code_ni: str, at_idx: int, limit: int) -> int:
    k = _skip_ws(code_ni, at_idx + 1)
    m_tgt = re.match(r"([A-Za-z_]\w*)\s*:", code_ni[k:limit])
    if m_tgt:
        k = _skip_ws(code_ni, k + m_tgt.end())
    if k < limit and code_ni[k] == "[":
        return _skip_balanced(code_ni, k, "[", "]")
    m_ch = re.match(_IDENT + r"(?:\s*\.\s*" + _IDENT + r")*", code_ni[k:limit])
    if m_ch:
        k = _skip_ws(code_ni, k + m_ch.end())
    if k < limit and code_ni[k] == "<":
        k = _skip_ws(code_ni, _skip_balanced(code_ni, k, "<", ">"))
    if k < limit and code_ni[k] == "(":
        k = _skip_balanced(code_ni, k, "(", ")")
    return k


def _first_paren_after_class_or_ctor(code_ni: str, kw_end: int, limit: int, is_type: bool) -> Optional[Tuple[int, int]]:
    k = kw_end
    while k < limit:
        if code_ni[k] == "@":
            nxt_k = _skip_annotation_at(code_ni, k, limit)
            k = nxt_k if nxt_k > k else k + 1
            continue
        if code_ni[k] == "<":
            k = _skip_balanced(code_ni, k, "<", ">")
            continue
        if code_ni[k] == "(":
            close_p = _match_delim(code_ni, k, "(", ")")
            if close_p >= 0 and close_p < limit:
                return (k, close_p)
            return None
        if is_type and code_ni[k] in (":", "="):
            break
        if not is_type and code_ni[k] in (":", "=", "{"):
            break
        k += 1
    return None


def _extract_when_val_name(inner: str) -> Set[str]:
    s = _strip_leading_type_annotations(inner.strip())
    m_val = re.match(r"val\s+(" + _IDENT + r")(?:\s*(?::|=)|\s*$)", s)
    if not m_val:
        return set()
    return {_norm_ident(m_val.group(1))}


def _enclosing_block_header_info(
    code_ni: str, brace_open: int, brace: List[int], paren: List[int]
) -> Tuple[Optional[str], Set[str], Set[str], bool]:
    """识别 `{` 所属语法结构 (`class`/`object`/`interface`/`fun`/`constructor`/`init`/`for`/`catch`/`when`/`set`) 及绑定名。"""
    if brace_open <= 0:
        return None, set(), set(), False
    target_d = brace[brace_open]
    target_p = paren[brace_open]
    j = brace_open - 1
    while j >= 0:
        if brace[j] < target_d or paren[j] < target_p:
            break
        if code_ni[j] in ("{", "}", ";") and brace[j] == target_d and paren[j] == target_p:
            break
        j -= 1
    header_start = j + 1
    hdr = code_ni[header_start:brace_open]
    kw_pat = re.compile(r"(?<![\w.])(class|object|interface|fun|constructor|init|val|var|for|when|if|while|catch|get|set)(?!\w)")
    matches = [
        m for m in kw_pat.finditer(hdr)
        if brace[header_start + m.start()] == target_d and paren[header_start + m.start()] == target_p
    ]
    if not matches:
        return None, set(), set(), False
    # 若存在同语句 `class ... constructor(...)`（允许跨行与 `@Ann(message=...)`/`<T : Any>`），必须保持类型关键字
    chosen = matches[-1]
    if chosen.group(1) in ("get", "set"):
        matched_accessor = False
        for prev_m in reversed(matches[:-1]):
            if prev_m.group(1) == "fun":
                pair_f = _first_paren_after_fun_header(code_ni, header_start + prev_m.end(), brace_open)
                if pair_f is not None and pair_f[0] > header_start + chosen.start():
                    chosen = prev_m
                    matched_accessor = True
                break
            if prev_m.group(1) in ("val", "var"):
                # 若 get/set 仍在 val/var 的 `=` 初始化表达式 RHS 内部（如 `val r = get() { ... }`），则它是普通调用而非访问器
                p_start = header_start + prev_m.end()
                p_lim = header_start + chosen.start()
                eq_pos = -1
                pd_g = ad_g = 0
                for q in range(p_start, p_lim):
                    cq = code_ni[q]
                    if cq == "(":
                        pd_g += 1
                    elif cq == ")":
                        pd_g = max(0, pd_g - 1)
                    elif cq == "<":
                        ad_g += 1
                    elif cq == ">":
                        ad_g = max(0, ad_g - 1)
                    elif pd_g == 0 and ad_g == 0 and cq == "=" and not code_ni.startswith("==", q):
                        eq_pos = q
                        break
                if eq_pos >= 0:
                    init_end = _scan_expr_stmt_end(code_ni, eq_pos + 1, p_lim + 1)
                    if init_end >= p_lim:
                        chosen = prev_m
                matched_accessor = True
                break
            if prev_m.group(1) in ("class", "object", "interface", "constructor", "init"):
                break
        if not matched_accessor:
            return "val", set(), set(), False
    elif chosen.group(1) == "constructor":
        for prev_m in reversed(matches[:-1]):
            if prev_m.group(1) in ("class", "object", "interface"):
                between = code_ni[header_start + prev_m.end():header_start + chosen.start()]
                if ";" not in between:
                    # 校验类关键字与 constructor 之间只包含类名、可选泛型、注解和修饰符
                    pos_b = _skip_ws(between, 0)
                    m_cname = re.match(_IDENT, between[pos_b:])
                    if m_cname:
                        pos_b = _skip_ws(between, pos_b + m_cname.end())
                        if pos_b < len(between) and between[pos_b] == "<":
                            pos_b = _skip_ws(between, _skip_balanced(between, pos_b, "<", ">"))
                        rest_b = _strip_leading_type_annotations(between[pos_b:].strip())
                        while True:
                            m_vm = re.match(r"^(?:private|public|internal|protected|actual|expect)(?:\s+|$)", rest_b)
                            if not m_vm:
                                break
                            rest_b = _strip_leading_type_annotations(rest_b[m_vm.end():].strip())
                        if rest_b == "":
                            chosen = prev_m
                            break
            elif prev_m.group(1) in ("fun", "val", "var", "init"):
                break
    kw = chosen.group(1)
    kw_abs_start = header_start + chosen.start()
    kw_abs_end = header_start + chosen.end()
    if kw in ("if", "while", "val", "var"):
        return ("val" if kw in ("val", "var") else kw), set(), set(), False
    if kw == "get":
        p = _skip_ws(code_ni, kw_abs_end)
        if p < brace_open and code_ni[p] == "(":
            return "fun", set(), set(), False
        return "val", set(), set(), False
    if kw == "init":
        return "init", set(), set(), False
    if kw == "catch":
        p = _skip_ws(code_ni, kw_abs_end)
        if p < brace_open and code_ni[p] == "(":
            close_p = _match_delim(code_ni, p, "(", ")")
            if close_p >= 0 and close_p < brace_open:
                return "catch", _param_names_from_paren(code_ni, p, close_p), set(), False
        return "catch", set(), set(), False
    if kw == "when":
        p = _skip_ws(code_ni, kw_abs_end)
        if p < brace_open and code_ni[p] == "(":
            close_p = _match_delim(code_ni, p, "(", ")")
            if close_p >= 0 and close_p < brace_open:
                return "when", _extract_when_val_name(code_ni[p + 1:close_p]), set(), False
        return "when", set(), set(), False
    if kw == "for":
        p = _skip_ws(code_ni, kw_abs_end)
        if p < brace_open and code_ni[p] == "(":
            close_p = _match_delim(code_ni, p, "(", ")")
            if close_p >= 0 and close_p < brace_open:
                inner = code_ni[p + 1:close_p]
                m_in = re.search(r"\bin\b", inner)
                if m_in:
                    return "for", _extract_binding_names(inner[:m_in.start()]), set(), False
        return "for", set(), set(), False
    if kw == "set":
        p = _skip_ws(code_ni, kw_abs_end)
        if p < brace_open and code_ni[p] == "(":
            close_p = _match_delim(code_ni, p, "(", ")")
            if close_p >= 0 and close_p < brace_open:
                return "fun", _param_names_from_paren(code_ni, p, close_p), set(), False
        return "fun", set(), set(), False
    if kw in ("class", "object", "interface"):
        prefix = code_ni[header_start:kw_abs_start]
        is_inner = bool(re.search(r"(?<![\w.])inner\s+$", prefix))
        pair = _first_paren_after_class_or_ctor(code_ni, kw_abs_end, brace_open, True)
        if pair is None:
            return kw, set(), set(), is_inner
        prop_p, ctor_p = _split_primary_ctor_params(code_ni, pair[0], pair[1])
        return kw, prop_p, ctor_p, is_inner
    if kw == "constructor":
        pair = _first_paren_after_class_or_ctor(code_ni, kw_abs_end, brace_open, False)
        if pair is None:
            return "constructor", set(), set(), False
        return "constructor", _param_names_from_paren(code_ni, pair[0], pair[1]), set(), False
    if kw == "fun":
        pair = _first_paren_after_fun_header(code_ni, kw_abs_end, brace_open)
        if pair is None:
            return "fun", set(), set(), False
        return "fun", _param_names_from_paren(code_ni, pair[0], pair[1]), set(), False
    return None, set(), set(), False


def _fn_body_kind_and_eq(code_ni: str, close_p: int, limit: int) -> Tuple[Optional[str], int]:
    """从函数参数列表闭合 `)` 出发，在 depth==0 判定是块体 `{` 还是表达式体 `=`，跳过 `: () -> Int` 等返回类型括号。"""
    i = close_p + 1
    p_d = a_d = 0
    while i < limit:
        c = code_ni[i]
        if code_ni.startswith("->", i):
            i += 2
            continue
        if c == "(":
            p_d += 1
        elif c == ")":
            p_d = max(0, p_d - 1)
        elif c == "<":
            a_d += 1
        elif c == ">":
            a_d = max(0, a_d - 1)
        elif p_d == 0 and a_d == 0:
            if c == "{":
                return "block", i
            if c == "=" and not code_ni.startswith("==", i):
                return "expr", i
        i += 1
    return None, -1


def _active_local_val_names_in_block(
    code_ni: str, brace: List[int], paren: List[int], open_b: int, pos: int
) -> Set[str]:
    """提取 `{ ... }` 内位于 `pos` 之前、同深度的活跃 `val`/`var` 绑定及无花括号 `for (x in xs) stmt` 绑定。"""
    names: Set[str] = set()
    target_d = brace[open_b] + 1
    target_p = paren[open_b]
    val_pat = re.compile(r"(?<![\w.])(?:val|var)(?!\w)")
    for_pat = re.compile(r"(?<![\w.])for(?=\s*\()")
    i = open_b + 1
    while i < pos:
        if brace[i] != target_d or paren[i] != target_p:
            i += 1
            continue
        m_for = for_pat.match(code_ni, i)
        if m_for:
            p_f = _skip_ws(code_ni, m_for.end())
            close_f = _match_delim(code_ni, p_f, "(", ")") if p_f < pos and code_ni[p_f] == "(" else -1
            if close_f >= 0 and close_f < pos:
                after_f = _skip_ws(code_ni, close_f + 1)
                if after_f < pos and code_ni[after_f] != "{":
                    body_end = _scan_expr_stmt_end(code_ni, after_f, pos + 1)
                    if pos <= body_end:
                        inner = code_ni[p_f + 1:close_f]
                        m_in = re.search(r"\bin\b", inner)
                        if m_in:
                            names.update(_extract_binding_names(inner[:m_in.start()]))
                i = close_f + 1
                continue
        m = val_pat.match(code_ni, i)
        if not m:
            i += 1
            continue
        j = _skip_ws(code_ni, m.end())
        if j >= pos:
            break
        cand: Set[str] = set()
        after_name = -1
        if code_ni[j] == "(":
            close_p = _match_delim(code_ni, j, "(", ")")
            if close_p >= 0 and close_p < pos:
                cand = _extract_binding_names(code_ni[j + 1:close_p])
                after_name = close_p + 1
        else:
            m_id = _IDENT_RE.match(code_ni, j)
            if m_id and m_id.end() <= pos:
                cand = {_norm_ident(m_id.group())}
                after_name = m_id.end()
        if not cand or after_name < 0:
            i = m.end()
            continue
        # 跳过可选 `: Type`，找 `=` 或 `by`，计算 RHS 结束偏移 `init_end`；仅当 `init_end < pos` 时生效（禁止 RHS 自遮）
        k = after_name
        p_d = a_d = 0
        init_end = after_name
        while k < pos:
            ck = code_ni[k]
            if ck == "(":
                p_d += 1
            elif ck == ")":
                p_d = max(0, p_d - 1)
            elif ck == "<":
                a_d += 1
            elif ck == ">":
                a_d = max(0, a_d - 1)
            elif p_d == 0 and a_d == 0:
                if ck == "=" and not code_ni.startswith("==", k):
                    init_end = _scan_expr_stmt_end(code_ni, k + 1, pos + 1)
                    break
                if re.match(r"by(?!\w)", code_ni[k:]):
                    init_end = _scan_expr_stmt_end(code_ni, k + 2, pos + 1)
                    break
                if ck in (";", "\n"):
                    init_end = k
                    break
            k += 1
        else:
            init_end = k
        if init_end < pos:
            names.update(cand)
        i = max(after_name, min(init_end + 1, pos))
    return names


def _check_enclosing_param_default_or_delegation(code_ni: str, brace: List[int], paren: List[int], head: str, pos: int) -> bool:
    """检查默认实参前序形参 `fun f(dagger: F, x: Any = dagger...)`、次构造 `: this(...)` 委托与类继承 `: Base(...)`。"""
    i = pos - 1
    p_d = 0
    while i >= 0:
        c = code_ni[i]
        if c == ")":
            p_d += 1
        elif c == "(":
            if p_d > 0:
                p_d -= 1
            else:
                open_p = i
                close_p = _match_delim(code_ni, open_p, "(", ")")
                if close_p >= pos:
                    target_d = brace[open_p]
                    target_p = paren[open_p]
                    j = open_p - 1
                    while j >= 0:
                        if brace[j] < target_d or paren[j] < target_p:
                            break
                        if code_ni[j] in ("{", "}", ";", "=") and brace[j] == target_d and paren[j] == target_p:
                            break
                        j -= 1
                    stmt_start = j + 1
                    prefix = code_ni[stmt_start:open_p]
                    # A) `constructor(...) : this(...)` / `class Foo(...) : Base(...)` 委托/继承括号
                    m_deleg = re.search(r":\s*(?:this|super)\s*$", prefix)
                    if m_deleg:
                        before_colon = code_ni[stmt_start:stmt_start + m_deleg.start()]
                        m_ctor = re.search(r"(?<![\w.])constructor(?!\w)", before_colon)
                        if m_ctor:
                            pair = _first_paren_after_class_or_ctor(
                                code_ni, stmt_start + m_ctor.end(), stmt_start + m_deleg.start(), False
                            )
                            if pair and head in _param_names_from_paren(code_ni, pair[0], pair[1]):
                                return True
                    m_super = re.search(
                        r":\s*(?:" + _IDENT + r"(?:\s*\.\s*" + _IDENT + r")*(?:\s*<[^>]*>)?\s*)$", prefix
                    )
                    if m_super:
                        before_colon = code_ni[stmt_start:stmt_start + m_super.start()]
                        m_cls = re.search(r"(?<![\w.])class(?!\w)", before_colon)
                        if m_cls:
                            pair = _first_paren_after_class_or_ctor(
                                code_ni, stmt_start + m_cls.end(), stmt_start + m_super.start(), True
                            )
                            if pair and head in _param_names_from_paren(code_ni, pair[0], pair[1]):
                                return True
                    # B) `fun`/`class`/`constructor` 默认实参中的前序形参
                    kw_m = None
                    for m in re.finditer(r"(?<![\w.])(fun|class|constructor)(?!\w)", prefix):
                        if brace[stmt_start + m.start()] == target_d and paren[stmt_start + m.start()] == target_p:
                            kw_m = m
                    if kw_m is not None:
                        kw = kw_m.group(1)
                        pair = (
                            _first_paren_after_fun_header(code_ni, stmt_start + kw_m.end(), close_p + 1)
                            if kw == "fun"
                            else _first_paren_after_class_or_ctor(code_ni, stmt_start + kw_m.end(), close_p + 1, kw == "class")
                        )
                        if pair and pair[0] == open_p:
                            spans = _split_params_with_spans(code_ni, open_p, close_p)
                            if spans:
                                for idx, (s_p, e_p, item) in enumerate(spans):
                                    if s_p <= pos <= e_p:
                                        eq_rel = -1
                                        pd2 = ad2 = bd2 = 0
                                        for k_rel, ch_k in enumerate(item):
                                            if ch_k == "(":
                                                pd2 += 1
                                            elif ch_k == ")":
                                                pd2 = max(0, pd2 - 1)
                                            elif ch_k == "<":
                                                ad2 += 1
                                            elif ch_k == ">":
                                                if k_rel == 0 or item[k_rel - 1] != "-":
                                                    ad2 = max(0, ad2 - 1)
                                            elif ch_k == "[":
                                                bd2 += 1
                                            elif ch_k == "]":
                                                bd2 = max(0, bd2 - 1)
                                            elif ch_k == "=" and pd2 == ad2 == bd2 == 0:
                                                eq_rel = k_rel
                                                break
                                        if eq_rel >= 0 and pos > s_p + eq_rel:
                                            for prev_idx in range(idx):
                                                if head in _extract_binding_names(spans[prev_idx][2]):
                                                    return True
                                        break
        i -= 1
    return False


def _has_value_shadow_at(pf: ParsedFile, head: str, pos: int) -> bool:
    """检查单文件词法作用域内调用点 `pos` 是否存在同名值绑定（形参/属性/局部变量/catch/when val/for/lambda/默认实参）。"""
    code_ni = pf.code_ni
    # 1) 参数默认值前序形参 & 次构造委托 `: this(...)`
    if _check_enclosing_param_default_or_delegation(code_ni, pf.brace, pf.paren, head, pos):
        return True

    # 2) 包围 `pos` 的表达式体函数（含顶层、类成员及块内局部表达式体 `fun local(...) = ...`），严禁语句结束后泄漏
    expr_member_scopes: Set[int] = set()
    for lds in pf.shadow_decls.values():
        for ld_fn in lds:
            if ld_fn.kw != "fun" or ld_fn.header_start >= pos:
                continue
            if not (ld_fn.scope_start <= pos <= ld_fn.scope_end):
                continue
            pair = _first_paren_after_fun_header(code_ni, ld_fn.header_end, pos)
            if pair is None:
                continue
            kind, eq_or_b = _fn_body_kind_and_eq(code_ni, pair[1], pos)
            if kind == "expr" and eq_or_b < pos:
                expr_end = _scan_expr_stmt_end(code_ni, eq_or_b + 1, ld_fn.scope_end)
                if pos <= expr_end:
                    expr_member_scopes.add(ld_fn.scope_start)
                    if head in _param_names_from_paren(code_ni, pair[0], pair[1]):
                        return True

    # 检查表达式体属性 getter/setter (`val p get() = ...` / `var p set(v) = ...`)
    stmt_back = pos - 1
    while stmt_back >= 0 and pf.brace[stmt_back] == pf.brace[pos] and pf.paren[stmt_back] == pf.paren[pos]:
        if code_ni[stmt_back] in ("{", "}", ";"):
            break
        stmt_back -= 1
    cur_stmt_prefix = code_ni[stmt_back + 1:pos]
    m_acc = re.search(r"(?<![\w.])(get|set)\s*\(([^)]*)\)\s*=", cur_stmt_prefix)
    if m_acc:
        # 标记直接包含 `pos` 的类作用域为已跨入 accessor 成员边界
        b_scan = pos - 1
        b_d2 = 0
        while b_scan >= 0:
            if code_ni[b_scan] == "}":
                b_d2 += 1
            elif code_ni[b_scan] == "{":
                if b_d2 > 0:
                    b_d2 -= 1
                else:
                    expr_member_scopes.add(b_scan)
                    break
            b_scan -= 1
        if m_acc.group(1) == "set" and head in _extract_binding_names(m_acc.group(2)):
            return True

    # 3) 收集包围 `pos` 的全部 `{ ... }` 作用域帧（自内向外），由直接子帧类型精确判断普通主构造参数可见性
    frames: List[Tuple[int, Optional[str], Set[str], Set[str], bool]] = []
    depth = 0
    i = pos - 1
    while i >= 0:
        ch = code_ni[i]
        if ch == "}":
            depth += 1
        elif ch == "{":
            if depth > 0:
                depth -= 1
            else:
                arrow_pos = -1
                k = i + 1
                b_d = p_d = 0
                while k < pos:
                    ck = code_ni[k]
                    if ck == "{":
                        b_d += 1
                    elif ck == "}":
                        b_d = max(0, b_d - 1)
                    elif ck == "(":
                        p_d += 1
                    elif ck == ")":
                        p_d = max(0, p_d - 1)
                    elif code_ni.startswith("->", k) and b_d == 0 and p_d == 0:
                        arrow_pos = k
                        break
                    elif ck == ";" and b_d == 0 and p_d == 0:
                        break
                    k += 1
                if arrow_pos > i and head in _extract_binding_names(code_ni[i + 1:arrow_pos]):
                    return True
                owner_kw, hdr_params, ctor_only_params, is_inner = _enclosing_block_header_info(
                    code_ni, i, pf.brace, pf.paren
                )
                frames.append((i, owner_kw, hdr_params, ctor_only_params, is_inner))
        i -= 1

    crossed_non_inner_type = False
    reachable_class_scopes: Set[int] = {0}
    for idx, (frame_open, owner_kw, hdr_params, ctor_only_params, is_inner) in enumerate(frames):
        if owner_kw in ("fun", "constructor", "for", "catch", "when"):
            if head in hdr_params:
                return True
        elif owner_kw in ("class", "object", "interface"):
            if not crossed_non_inner_type:
                reachable_class_scopes.add(frame_open)
                if head in hdr_params:
                    return True
            child_blocks_ctor = (
                idx > 0 and frames[idx - 1][1] in ("fun", "constructor", "class", "object", "interface")
            ) or (frame_open in expr_member_scopes)
            if not child_blocks_ctor and head in ctor_only_params:
                return True
            if not is_inner:
                crossed_non_inner_type = True
        if owner_kw not in ("class", "object", "interface"):
            if head in _active_local_val_names_in_block(code_ni, pf.brace, pf.paren, frame_open, pos):
                return True

    # 4) 顶层及可达类体属性 `val`/`var`（支持前向引用；不跨非 `inner` 嵌套类）
    for d in pf.shadow_decls.get(head, ()):
        if not d.is_ext and d.kw in ("val", "var") and d.scope_start in reachable_class_scopes:
            if d.scope_start <= pos <= d.scope_end:
                return True
    return False


def _is_shadowed_at(
    pf: ParsedFile,
    pos: int,
    is_dot_call: bool,
    name: str,
    target_is_ext: bool,
    target_recv: Optional[str],
    target_params: Optional[Tuple[str, ...]],
    target_kw: str,
    callee_chain: Optional[str] = None,
    import_map: Optional[Dict[str, str]] = None,
) -> bool:
    for ld in pf.shadow_decls.get(name, ()):
        if not (ld.scope_start <= pos <= ld.scope_end):
            continue
        if not target_is_ext:
            if not ld.is_ext and ld.scope_start == 0:
                return True
            continue
        same_kind = (ld.kw == target_kw)
        same_recv = (ld.recv_type is not None and target_recv is not None and ld.recv_type == target_recv)
        same_sig = True if target_kw != "fun" else (
            ld.param_sig is not None and target_params is not None and ld.param_sig == target_params
        )
        local_ctor_shadow = False
        if is_dot_call and not same_recv and ld.is_ext and same_kind and same_sig and callee_chain:
            local_chain = _local_recv_base_chain(ld.recv_type)
            if local_chain and local_chain == callee_chain:
                head = callee_chain.split(".", 1)[0]
                if (not import_map or head not in import_map) and not _has_value_shadow_at(pf, head, pos):
                    local_ctor_shadow = True
        exact_ext_shadow = ld.is_ext and same_kind and (same_recv or local_ctor_shadow) and same_sig
        if is_dot_call:
            if exact_ext_shadow:
                return True
        else:
            if (not ld.is_ext) or exact_ext_shadow:
                return True
    return False


def _matches_symbol_in_file(
    pf: ParsedFile,
    name: str,
    is_ext: bool,
    target_recv: Optional[str],
    target_params: Optional[Tuple[str, ...]],
    target_kw: str,
) -> bool:
    if not is_ext and name in pf.top_declared:
        return False
    masked = _mask_spans(pf.code_ni, pf.decl_spans)
    esc = re.escape(name)
    name_pat = r"(?:`" + esc + r"`|" + esc + r")"
    for m in re.finditer(r"(?<![\w.`])" + name_pat + r"(?!\w)", masked):
        if not _is_shadowed_at(pf, m.start(), False, name, is_ext, target_recv, target_params, target_kw):
            return True
    if is_ext:
        import_map = _build_import_map(pf.imports) if any(
            _local_recv_base_chain(ld.recv_type) for ld in pf.shadow_decls.get(name, ())
        ) else None
        for m in re.finditer(r"\.\s*" + name_pat + r"(?!\w)", masked):
            callee_chain = _expr_callee_chain_before_dot(masked, m.start()) if import_map is not None else None
            if not _is_shadowed_at(
                pf, m.start(), True, name, True, target_recv, target_params, target_kw, callee_chain, import_map
            ):
                return True
    return False


def strongly_connected_components(nodes: List[str], edges: Set[Tuple[str, str]]) -> List[List[str]]:
    adj: Dict[str, List[str]] = {n: [] for n in nodes}
    for u, v in sorted(edges):
        adj[u].append(v)
    index: Dict[str, int] = {}
    low: Dict[str, int] = {}
    on_stack: Set[str] = set()
    stack: List[str] = []
    sccs: List[List[str]] = []
    counter = 0
    for root in nodes:
        if root in index:
            continue
        index[root] = low[root] = counter
        counter += 1
        stack.append(root)
        on_stack.add(root)
        work = [(root, iter(adj[root]))]
        while work:
            v, it = work[-1]
            advanced = False
            for w in it:
                if w not in index:
                    index[w] = low[w] = counter
                    counter += 1
                    stack.append(w)
                    on_stack.add(w)
                    work.append((w, iter(adj[w])))
                    advanced = True
                    break
                if w in on_stack:
                    low[v] = min(low[v], index[w])
            if advanced:
                continue
            work.pop()
            if work:
                u = work[-1][0]
                low[u] = min(low[u], low[v])
            if low[v] == index[v]:
                comp = []
                while True:
                    w = stack.pop()
                    on_stack.discard(w)
                    comp.append(w)
                    if w == v:
                        break
                sccs.append(sorted(comp))
    return sccs


class ScanResult:
    def __init__(self) -> None:
        self.file_count = 0
        self.packages: List[str] = []
        self.components: Dict[str, str] = {}
        self.unknown_components: Dict[str, List[str]] = {}
        self.unsupported_refs: Dict[str, List[str]] = {}
        self.violations: Dict[str, List[str]] = OrderedDict((r, []) for r in RULES)
        self.notes: Dict[str, Dict[str, str]] = OrderedDict((r, {}) for r in RULES)
        self.sccs: List[List[str]] = []
        self.scc_edges: List[List[Tuple[str, str]]] = []

    def add(self, rule: str, entry: str, note: str = "") -> None:
        bucket = self.notes[rule]
        if entry in bucket:
            if note and note not in bucket[entry]:
                bucket[entry] = bucket[entry] + ", " + note
            return
        bucket[entry] = note
        self.violations[rule].append(entry)


def _match_in_spans(pos: int, spans: List[Tuple[int, int]]) -> bool:
    return any(s <= pos < e for s, e in spans)


def _collect_refs_for_file(
    rel: str,
    pf: ParsedFile,
    packages: Set[str],
    symbols: Dict[str, Dict[str, List[Tuple[str, bool, Optional[str], Optional[Tuple[str, ...]], str]]]],
    refs: Dict[Tuple[str, str, str, Optional[str]], Set[str]],
    res: ScanResult,
) -> None:
    for err in pf.parse_errors:
        res.unsupported_refs.setdefault(rel, []).append(err)

    for imp in pf.imports:
        fqn = imp.fqn
        if fqn != ROOT_PKG and not fqn.startswith(ROOT_PKG + "."):
            continue
        if imp.is_star:
            target = _resolve_fqn(fqn, packages, symbols) if fqn != ROOT_PKG else None
            if target:
                dp, ds = target
                if ds not in GENERATED_SYMBOLS:
                    refs.setdefault((rel, dp, ds, None), set()).add("star-import")
                continue
            dp = "" if fqn == ROOT_PKG else fqn[len(ROOT_PKG) + 1:]
            if dp not in packages:
                res.unsupported_refs.setdefault(rel, []).append("无法解析站内星号导入: %s.*" % fqn)
                continue
            matched = 0
            for sym, entries in symbols.get(dp, {}).items():
                for drel, is_ext, recv_type, param_sig, kw in entries:
                    if drel == rel:
                        continue
                    if _matches_symbol_in_file(pf, sym, is_ext, recv_type, param_sig, kw):
                        refs.setdefault((rel, dp, sym, drel), set()).add("star-import")
                        matched += 1
            if matched == 0:
                res.unsupported_refs.setdefault(rel, []).append(
                    "星号导入未解析到已知目标符号（避免静默漏检）: %s.*" % fqn
                )
            continue

        if fqn == ROOT_PKG:
            res.unsupported_refs.setdefault(rel, []).append("无法解析裸包导入: %s" % fqn)
            continue
        target = _resolve_fqn(fqn, packages, symbols)
        if not target:
            res.unsupported_refs.setdefault(rel, []).append("无法解析站内导入: %s" % fqn)
            continue
        dp, ds = target
        if ds in GENERATED_SYMBOLS:
            continue
        refs.setdefault((rel, dp, ds, None), set()).add("alias-import" if imp.alias else "import")

    chain_spans: List[Tuple[int, int]] = []
    for m in _PKG_CHAIN_RE.finditer(pf.code_ni):
        chain_spans.append((m.start(), m.end()))
        chain = _norm_chain(m.group())
        target = _resolve_fqn(chain, packages, symbols)
        if not target:
            res.unsupported_refs.setdefault(rel, []).append("无法解析全限定引用: %s" % chain)
            continue
        dp, ds = target
        if ds in GENERATED_SYMBOLS:
            continue
        refs.setdefault((rel, dp, ds, None), set()).add("fqn")

    for m in _ROOT_PKG_MENTION_RE.finditer(pf.code_ni):
        if not _match_in_spans(m.start(), chain_spans):
            snippet = pf.code_ni[m.start():min(len(pf.code_ni), m.start() + 60)].splitlines()[0].strip()
            res.unsupported_refs.setdefault(rel, []).append("无法识别的站内包前缀用法: %s" % snippet)

    # 同包可见调用：逐一遍历同包全部同名重载条目，排除声明标识符掩码与精准作用域/接收者/形参遮蔽
    for name, entries in symbols.get(pf.pkg, {}).items():
        for drel, is_ext, recv_type, param_sig, kw in entries:
            if drel == rel:
                continue
            if _matches_symbol_in_file(pf, name, is_ext, recv_type, param_sig, kw):
                refs.setdefault((rel, pf.pkg, name, drel), set()).add("same-package")


def _iter_annotations(code_ni: str) -> List[str]:
    """词法级提取注解名列表，支持 `@Ann`、`@target:Ann`、`@[Ann1 Ann2]`、`@target:[...]` 及反引号/空格。"""
    names: List[str] = []
    n = len(code_ni)
    pos = 0
    while pos < n:
        idx = code_ni.find("@", pos)
        if idx < 0:
            break
        pos = idx + 1
        # 跳过 labels / return@label / this@Outer
        if idx > 0 and (code_ni[idx - 1].isalnum() or code_ni[idx - 1] in ("_", "$", "`")):
            continue
        i = _skip_ws(code_ni, pos)
        # 跳过可选 use-site target (`file:`, `get:`, ...)
        m_tgt = re.match(r"([A-Za-z_]\w*)\s*:", code_ni[i:])
        if m_tgt:
            i = _skip_ws(code_ni, i + m_tgt.end())
        if i < n and code_ni[i] == "[":
            end_br = _match_delim(code_ni, i, "[", "]")
            if end_br < 0:
                continue
            sub = code_ni[i + 1:end_br]
            j = 0
            sn = len(sub)
            chain_re = re.compile(_IDENT + r"(?:\s*\.\s*" + _IDENT + r")*")
            while j < sn:
                j = _skip_ws(sub, j)
                if j < sn and sub[j] in (",", ";"):
                    j += 1
                    continue
                m_ch = chain_re.match(sub, j)
                if not m_ch:
                    j += 1
                    continue
                names.append(_norm_chain(m_ch.group()))
                j = _skip_ws(sub, m_ch.end())
                if j < sn and sub[j] == "<":
                    j = _skip_ws(sub, _skip_balanced(sub, j, "<", ">"))
                if j < sn and sub[j] == "(":
                    j = _skip_ws(sub, _skip_balanced(sub, j, "(", ")"))
            pos = end_br + 1
            continue
        m_ch = re.match(_IDENT + r"(?:\s*\.\s*" + _IDENT + r")*", code_ni[i:])
        if m_ch:
            names.append(_norm_chain(m_ch.group()))
            pos = i + m_ch.end()
    return names


def _extract_simple_typealias_target(raw_rhs: str) -> Optional[str]:
    """剥离外层括号与类型注解后，仅当剩余部分为纯点号标识链时返回类型名（函数类型与泛型自然返回 None）。"""
    s = raw_rhs.strip()
    while True:
        prev = s
        s = _strip_leading_type_annotations(s).strip()
        if s.startswith("(") and _match_delim(s, 0, "(", ")") == len(s) - 1:
            s = s[1:-1].strip()
        if s == prev:
            break
    if re.fullmatch(_IDENT + r"(?:\s*\.\s*" + _IDENT + r")*", s):
        return _norm_chain(s)
    return None


def _scan_typealias_rhs_end(code_ni: str, eq_end: int, brace: List[int], paren: List[int]) -> int:
    """按类型语法消费 typealias `=` 后的完整类型表达式，兼容注解换行 `@Marker\\n Type` 与换行箭头 `\\n -> Unit`。"""
    _ = brace, paren
    n = len(code_ni)
    i = _skip_ws(code_ni, eq_end)
    chain_pat = re.compile(_IDENT + r"(?:\s*\.\s*" + _IDENT + r")*")
    while i < n:
        # 跳过注解前缀（含换行）与函数类型前置 modifier (`suspend`)
        while True:
            i = _skip_ws(code_ni, i)
            if i < n and code_ni[i] == "@":
                i = _skip_ws(code_ni, i + 1)
                m_tgt = re.match(r"([A-Za-z_]\w*)\s*:", code_ni[i:])
                if m_tgt:
                    i = _skip_ws(code_ni, i + m_tgt.end())
                if i < n and code_ni[i] == "[":
                    i = _skip_balanced(code_ni, i, "[", "]")
                    continue
                m_ch = chain_pat.match(code_ni, i)
                if m_ch:
                    i = _skip_ws(code_ni, m_ch.end())
                if i < n and code_ni[i] == "<":
                    i = _skip_ws(code_ni, _skip_balanced(code_ni, i, "<", ">"))
                if i < n and code_ni[i] == "(":
                    i = _skip_balanced(code_ni, i, "(", ")")
                continue
            if re.match(r"suspend(?=\s*\()", code_ni[i:]):
                i += 7
                continue
            if re.match(r"suspend(?=\s+(?:" + _IDENT + r"|@))", code_ni[i:]):
                after_s = _skip_ws(code_ni, i + 7)
                if not re.match(
                    r"(?:fun|val|var|class|interface|object|typealias|package|import)\b|"
                    r"(?:private|internal|protected|public|abstract|sealed|open|data|value|enum|annotation|inline|noinline|crossinline|override|expect|actual|operator|infix|tailrec|external|const|lateinit)\s+"
                    r"(?:class|interface|object|typealias|fun|val|var|open|abstract|sealed|data|value|enum|annotation|inner|inline|private|internal|protected|public)\b",
                    code_ni[after_s:],
                ):
                    i += 7
                    continue
            break
        # 消费类型主体：括号函数类型 `(A)` 或点号类型链 `Foo.Bar<...>`
        if i < n and code_ni[i] == "(":
            close_p = _match_delim(code_ni, i, "(", ")")
            if close_p < 0:
                return n
            i = close_p + 1
        else:
            m_id = chain_pat.match(code_ni, i)
            if not m_id:
                break
            i = m_id.end()
            while True:
                k = _skip_ws(code_ni, i)
                if k < n and code_ni[k] == "<":
                    i = _skip_balanced(code_ni, k, "<", ">")
                    continue
                if k < n and code_ni[k] == "?":
                    i = k + 1
                    continue
                break
        # 消费可空/接收者函数类型 `.()`/成员类型链 `.Sub`/换行 `-> ReturnType`
        while True:
            k = _skip_ws(code_ni, i)
            if k < n and code_ni[k] == "?":
                i = k + 1
                continue
            if k < n and code_ni[k] == ".":
                after_dot = _skip_ws(code_ni, k + 1)
                if after_dot < n and code_ni[after_dot] == "(":
                    close_p = _match_delim(code_ni, after_dot, "(", ")")
                    if close_p < 0:
                        return n
                    i = close_p + 1
                    continue
                m_sub = chain_pat.match(code_ni, after_dot)
                if m_sub:
                    i = m_sub.end()
                    while True:
                        kk = _skip_ws(code_ni, i)
                        if kk < n and code_ni[kk] == "<":
                            i = _skip_balanced(code_ni, kk, "<", ">")
                            continue
                        if kk < n and code_ni[kk] == "?":
                            i = kk + 1
                            continue
                        break
                    continue
            break
        nxt = _skip_ws(code_ni, i)
        if code_ni.startswith("->", nxt):
            i = nxt + 2
            continue
        break
    return i


def _resolve_dagger_module_fqns(parsed: "OrderedDict[str, ParsedFile]") -> Set[str]:
    """跨文件固定点计算所有最终解析到 dagger.Module 的项目内 typealias FQN（支持括号与类型注解包装，排除函数类型）。"""
    ta_hdr_pat = re.compile(r"(?<![\w.])typealias\s+(" + _IDENT + r")\s*=")
    edges: List[Tuple[str, ParsedFile, str]] = []
    for pf in parsed.values():
        full_pkg = ROOT_PKG + ("." + pf.pkg if pf.pkg else "")
        for m in ta_hdr_pat.finditer(pf.code_ni):
            if pf.brace[m.start()] == 0 and pf.paren[m.start()] == 0:
                end_rhs = _scan_typealias_rhs_end(pf.code_ni, m.end(), pf.brace, pf.paren)
                rhs_chain = _extract_simple_typealias_target(pf.code_ni[m.end():end_rhs])
                if rhs_chain:
                    lhs_fqn = full_pkg + "." + _norm_ident(m.group(1))
                    edges.append((lhs_fqn, pf, rhs_chain))

    module_fqns: Set[str] = {_DAGGER_MODULE_FQN}
    changed = True
    while changed:
        changed = False
        for lhs_fqn, pf, rhs in edges:
            if lhs_fqn in module_fqns:
                continue
            resolved = False
            if rhs in module_fqns:
                resolved = True
            elif "." not in rhs:
                full_pkg = ROOT_PKG + ("." + pf.pkg if pf.pkg else "")
                import_map = _build_import_map(pf.imports)
                if rhs in import_map:
                    resolved = import_map[rhs] in module_fqns
                else:
                    if (full_pkg + "." + rhs) in module_fqns:
                        resolved = True
                    for imp in pf.imports:
                        if imp.is_star and (imp.fqn + "." + rhs) in module_fqns:
                            resolved = True
            else:
                head, rest = rhs.split(".", 1)
                import_map = _build_import_map(pf.imports)
                if head in import_map and (import_map[head] + "." + rest) in module_fqns:
                    resolved = True
            if resolved:
                module_fqns.add(lhs_fqn)
                changed = True
    return module_fqns


def _annotation_resolves_to_module(ann: str, pf: ParsedFile, module_fqns: Set[str]) -> bool:
    import_map = _build_import_map(pf.imports)
    if "." in ann:
        head, rest = ann.split(".", 1)
        expanded = (import_map[head] + "." + rest) if head in import_map else ann
        return expanded in module_fqns
    if ann in import_map:
        return import_map[ann] in module_fqns
    full_pkg = ROOT_PKG + ("." + pf.pkg if pf.pkg else "")
    if (full_pkg + "." + ann) in module_fqns:
        return True
    return any(imp.is_star and (imp.fqn + "." + ann) in module_fqns for imp in pf.imports)


def _has_dagger_module(pf: ParsedFile, module_fqns: Set[str]) -> bool:
    return any(_annotation_resolves_to_module(ann, pf, module_fqns) for ann in _iter_annotations(pf.code_ni))


def _innermost_type_scope(
    head: str, decl_pos: int, nested_type_scopes: Dict[str, List[Tuple[int, int]]]
) -> Optional[Tuple[int, int]]:
    best: Optional[Tuple[int, int]] = None
    for sc in nested_type_scopes.get(head, ()):
        if sc[0] <= decl_pos <= sc[1]:
            if best is None or (sc[1] - sc[0]) < (best[1] - best[0]):
                best = sc
    return best


def _resolve_pkg_types_in_sig(
    sig: Optional[str],
    pkg: str,
    pkg_top_names: Set[str],
    has_star: bool,
    has_non_stdlib_star: bool = False,
    decl_pos: int = 0,
    nested_type_scopes: Dict[str, List[Tuple[int, int]]] = None,
    private_top_types: Set[str] = frozenset(),
) -> Optional[str]:
    if sig is None or ("unresolved:" not in sig and "extpkg:" not in sig):
        return sig
    full_pkg = ROOT_PKG + ("." + pkg if pkg else "")
    nested_scopes = nested_type_scopes or {}

    def repl_unres(m: re.Match[str]) -> str:
        rel, chain = m.group(1), m.group(2)
        head = chain.split(".", 1)[0]
        sc = _innermost_type_scope(head, decl_pos, nested_scopes)
        if sc is not None:
            return "scoped:%s:%d:%s" % (rel, sc[0], chain)
        if head in private_top_types:
            return "fileprivate:%s:%s" % (rel, chain)
        if not has_star and head in pkg_top_names:
            return "%s.%s" % (full_pkg, chain)
        return m.group(0)

    def repl_extpkg(m: re.Match[str]) -> str:
        rel, chain = m.group(1), m.group(2)
        head = chain.split(".", 1)[0]
        sc = _innermost_type_scope(head, decl_pos, nested_scopes)
        if sc is not None:
            return "scoped:%s:%d:%s" % (rel, sc[0], chain)
        if head in private_top_types:
            return "fileprivate:%s:%s" % (rel, chain)
        if not has_non_stdlib_star and head not in pkg_top_names:
            return chain
        if not has_non_stdlib_star and head in pkg_top_names:
            return "%s.%s" % (full_pkg, chain)
        return "unresolved:%s:%s" % (rel, chain)

    out = re.sub(r"unresolved:([^:]+):([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)", repl_unres, sig)
    return re.sub(r"extpkg:([^:]+):([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)", repl_extpkg, out)


def _has_progress_collect(body: str, pf: ParsedFile) -> bool:
    """检查函数体中是否存在 `progress.collectAsState...<任意嵌套泛型>(...)` 订阅，支持 ?. 与 !!。"""
    fns: List[str] = [
        r"(?:`?androidx`?\s*\.\s*`?lifecycle`?\s*\.\s*`?compose`?\s*\.\s*)?`?collectAsStateWithLifecycle`?",
        r"(?:`?androidx`?\s*\.\s*`?compose`?\s*\.\s*`?runtime`?\s*\.\s*)?`?collectAsState`?",
    ]
    for imp in pf.imports:
        if not imp.is_star and imp.fqn in (_COLLECT_WITH_LIFECYCLE_FQN, _COLLECT_STATE_FQN):
            name = imp.alias or imp.fqn.rsplit(".", 1)[-1]
            esc = re.escape(name)
            fns.append(r"(?:`" + esc + r"`|" + esc + r")")
    fn_alt = "|".join(dict.fromkeys(fns))
    head_pat = re.compile(
        r"(?:\.\s*|\b)`?progress`?(?:\s+as\s+[^)]+)?(?:\s*\))*(?:\s*!!)?\s*\??\.\s*(?:" + fn_alt + r")(?=\s*(?:<|\())"
    )
    n = len(body)
    for m in head_pat.finditer(body):
        i = _skip_ws(body, m.end())
        if i < n and body[i] == "<":
            close = _match_delim(body, i, "<", ">")
            if close < 0:
                continue
            i = _skip_ws(body, close + 1)
        if i < n and body[i] == "(":
            return True
    return False


def scan_tree(root: Path) -> ScanResult:
    src_root = root.joinpath(*SRC_PARTS)
    if not src_root.is_dir():
        raise SystemExit("❌ 源码目录不存在: %s" % src_root)
    parsed: "OrderedDict[str, ParsedFile]" = OrderedDict()
    for path in sorted(src_root.rglob("*.kt")):
        rel = path.relative_to(src_root).as_posix()
        parsed[rel] = parse_file(rel, path.read_text(encoding="utf-8"))

    # 符号索引：包 → 顶层符号 → [(声明文件, 是否扩展声明, 接收者类型, 形参签名, kw)]（保留同名重载）
    # 先收集各包顶层可见符号集合，消解无星号导入文件中的同包类型（如同包 `Known`）
    pkg_top_names: Dict[str, Set[str]] = defaultdict(set)
    for pf in parsed.values():
        for name, _, _, _, _, _, _ in pf.decls:
            pkg_top_names[pf.pkg].add(name)

    for pf in parsed.values():
        has_star = any(imp.is_star for imp in pf.imports)
        has_non_stdlib_star = any(
            imp.is_star and not imp.fqn.startswith(_STDLIB_STAR_PREFIXES) for imp in pf.imports
        )
        top_names = pkg_top_names.get(pf.pkg, set())
        pf.decls = [
            (
                n, s, e, is_ext,
                _resolve_pkg_types_in_sig(rt, pf.pkg, top_names, has_star, has_non_stdlib_star, s, pf.nested_type_scopes, pf.private_top_types),
                tuple(
                    _resolve_pkg_types_in_sig(pt, pf.pkg, top_names, has_star, has_non_stdlib_star, s, pf.nested_type_scopes, pf.private_top_types) or pt
                    for pt in ps
                ) if ps is not None else None,
                kw,
            )
            for (n, s, e, is_ext, rt, ps, kw) in pf.decls
        ]
        for lds in pf.shadow_decls.values():
            for ld in lds:
                ld.recv_type = _resolve_pkg_types_in_sig(
                    ld.recv_type, pf.pkg, top_names, has_star, has_non_stdlib_star, ld.header_start, pf.nested_type_scopes, pf.private_top_types
                )
                if ld.param_sig is not None:
                    ld.param_sig = tuple(
                        _resolve_pkg_types_in_sig(
                            pt, pf.pkg, top_names, has_star, has_non_stdlib_star, ld.header_start, pf.nested_type_scopes, pf.private_top_types
                        ) or pt
                        for pt in ld.param_sig
                    )

    symbols: Dict[str, Dict[str, List[Tuple[str, bool, Optional[str], Optional[Tuple[str, ...]], str]]]] = defaultdict(lambda: defaultdict(list))
    seen_sym: Set[Tuple[str, str, str, bool, Optional[str], Optional[Tuple[str, ...]], str]] = set()
    for rel, pf in parsed.items():
        for name, _, _, is_ext, recv_type, param_sig, kw in pf.decls:
            key = (pf.pkg, name, rel, is_ext, recv_type, param_sig, kw)
            if key not in seen_sym:
                seen_sym.add(key)
                symbols[pf.pkg][name].append((rel, is_ext, recv_type, param_sig, kw))
    packages: Set[str] = set(symbols)
    for pkg in list(symbols):
        parts = pkg.split(".") if pkg else []
        for k in range(1, len(parts) + 1):
            packages.add(".".join(parts[:k]))

    res = ScanResult()
    res.file_count = len(parsed)
    res.packages = sorted(packages)
    comps: Dict[str, str] = {}
    for rel, pf in parsed.items():
        c = component_of(pf.pkg, pf.stem, pf.declared)
        comps[rel] = c
        if c not in ALL_COMPONENTS:
            res.unknown_components.setdefault(c, []).append(rel)
    res.components = comps

    refs: Dict[Tuple[str, str, str, Optional[str]], Set[str]] = {}
    for rel, pf in parsed.items():
        _collect_refs_for_file(rel, pf, packages, symbols, refs, res)

    def target_comps(dp: str, ds: str, drel_hint: Optional[str]) -> List[str]:
        if drel_hint and drel_hint in comps:
            return [comps[drel_hint]]
        entries = symbols.get(dp, {}).get(ds, [])
        found = [comps[e[0]] for e in entries if e[0] in comps]
        return found if found else [component_of(dp, "", set())]

    # 规则 1：分层依赖矩阵
    for (rel, dp, ds, drel_hint), _ in refs.items():
        sc = comps[rel]
        for dc in target_comps(dp, ds, drel_hint):
            if dc in LAYER_MATRIX.get(sc, ()):  # type: ignore[arg-type]
                entry = "%s -> %s.%s" % (rel, dp, ds) if dp else "%s -> %s" % (rel, ds)
                res.add(RULE_LAYERING, entry, "%s → %s" % (sc, dc))

    # 规则 2：非根包之间的强连通分量
    pkg_edges: Set[Tuple[str, str]] = set()
    for (rel, dp, _, _) in refs:
        sp = parsed[rel].pkg
        if sp and dp and sp != dp:
            pkg_edges.add((sp, dp))
    nodes = sorted({p for e in pkg_edges for p in e})
    sccs = [c for c in strongly_connected_components(nodes, pkg_edges) if len(c) >= 2]
    sccs.sort(key=lambda c: (-len(c), c))
    for comp in sccs:
        members = set(comp)
        cyc = sorted((u, v) for (u, v) in pkg_edges if u in members and v in members)
        res.scc_edges.append(cyc)
        label = "环(%d)" % len(comp)
        for u, v in cyc:
            res.add(RULE_SCC, "%s -> %s" % (u, v), label)
    res.sccs = sccs

    # 规则 3：生产代码引用 LegacySyncStoragePort
    for rel, pf in parsed.items():
        kinds: Set[str] = set()
        for imp in pf.imports:
            if not imp.is_star and imp.fqn.rsplit(".", 1)[-1] == LEGACY_PORT:
                kinds.add("alias-import" if imp.alias else "import")
        own = {m.start(1) for m in re.finditer(r"\bclass\s+(`?" + LEGACY_PORT + r"`?)(?![\w$])", pf.code_ni)}
        hits = [m for m in re.finditer(r"(?<![\w`])`?" + LEGACY_PORT + r"`?(?!\w)", pf.code_ni) if m.start() not in own]
        for m in hits:
            if m.start() > 0 and pf.code_ni[m.start() - 1] == ".":
                kinds.add("fqn")
            elif not any(imp.fqn.rsplit(".", 1)[-1] == LEGACY_PORT for imp in pf.imports):
                kinds.add("same-package")
        if kinds:
            res.add(RULE_LEGACY_PORT, rel, "引用方式: " + "/".join(sorted(kinds)))

    # 规则 4：@Module 写在 di/ 包之外（含跨文件 typealias 链）
    module_fqns = _resolve_dagger_module_fqns(parsed)
    for rel, pf in parsed.items():
        if not (pf.pkg == "di" or pf.pkg.startswith("di.")) and _has_dagger_module(pf, module_fqns):
            res.add(RULE_MODULE_OUTSIDE_DI, rel)

    # 规则 5：SyncPreviewScreen 顶层 Composable 直接订阅 viewModel.progress
    for rel, fn in SCREEN_PROGRESS_FILES.items():
        pf = parsed.get(rel)
        if pf is None:
            continue
        for body in function_bodies(pf, fn):
            if _has_progress_collect(body, pf):
                res.add(RULE_SCREEN_PROGRESS, rel, "%s() 内直接 collectAsState 订阅 progress" % fn)
                break

    for rule in RULES:
        res.violations[rule].sort()
    return res


# ----------------------------------------------------------------------------
# 基线比较
# ----------------------------------------------------------------------------

def empty_baseline() -> Dict[str, List[str]]:
    return OrderedDict((r, []) for r in RULES)


def normalize_baseline(data: object, from_history: bool = False) -> Dict[str, List[str]]:
    if (
        not isinstance(data, dict)
        or data.get("schema") != 1
        or "rules" not in data
        or not isinstance(data["rules"], dict)
    ):
        raise SystemExit("❌ 白名单格式错误：需要 {\"schema\": 1, \"rules\": {...}}")
    raw_rules = data["rules"]
    mapped_rules: Dict[str, List[str]] = {}
    for k, items in raw_rules.items():
        target = _LEGACY_RULE_ALIASES.get(k, k) if from_history else k
        if target not in RULES:
            raise SystemExit("❌ 白名单含未知规则节（已删除或拼写错误，请删减）: %s" % k)
        if not isinstance(items, list) or not all(isinstance(x, str) for x in items):
            raise SystemExit("❌ 白名单规则节 %s 不是字符串列表" % k)
        if len(set(items)) != len(items):
            raise SystemExit("❌ 白名单规则节 %s 含重复条目" % k)
        mapped_rules[target] = sorted(set(mapped_rules.get(target, [])) | set(items))
    out = empty_baseline()
    for rule in RULES:
        out[rule] = mapped_rules.get(rule, [])
    return out


def load_baseline(path: Path) -> Dict[str, List[str]]:
    if not path.is_file():
        raise SystemExit("❌ 白名单不存在: %s（首次初始化请运行 --write-baseline）" % path)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except ValueError as e:
        raise SystemExit("❌ 白名单不是合法 JSON: %s" % e)
    return normalize_baseline(data)


def write_baseline(path: Path, rules: Dict[str, List[str]]) -> None:
    payload = OrderedDict([("schema", 1), ("note", BASELINE_NOTE), ("rules", OrderedDict(
        (r, sorted(rules.get(r, []))) for r in RULES))])
    path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def _diff(a: Dict[str, List[str]], b: Dict[str, List[str]]) -> Dict[str, List[str]]:
    """a 中有而 b 中没有的条目（按规则）。"""
    out: Dict[str, List[str]] = OrderedDict()
    for rule in RULES:
        extra = sorted(set(a.get(rule, [])) - set(b.get(rule, [])))
        if extra:
            out[rule] = extra
    return out


def evaluate(actual: Dict[str, List[str]], baseline: Dict[str, List[str]]) -> Tuple[Dict[str, List[str]], Dict[str, List[str]]]:
    """返回 (新增违例 actual−baseline, 过时白名单 baseline−actual)。"""
    return _diff(actual, baseline), _diff(baseline, actual)


def prune(baseline: Dict[str, List[str]], actual: Dict[str, List[str]]) -> Dict[str, List[str]]:
    """只删不加：保留 baseline ∩ actual。"""
    return OrderedDict((r, sorted(set(baseline.get(r, [])) & set(actual.get(r, [])))) for r in RULES)


def _git(root: Path, *args: str, stdin_text: Optional[str] = None) -> Optional[subprocess.CompletedProcess[str]]:
    try:
        return subprocess.run(["git", *args], cwd=str(root), input=stdin_text, capture_output=True, text=True)
    except OSError:
        return None


def _baseline_from_ref(root: Path, ref: str) -> Optional[Dict[str, List[str]]]:
    proc = _git(root, "show", "%s:%s" % (ref, BASELINE_RELPATH))
    if proc is None or proc.returncode != 0:
        return None
    try:
        return normalize_baseline(json.loads(proc.stdout), from_history=True)
    except (ValueError, SystemExit):
        return None


def _batch_baseline_states(
    root: Path, refs: List[str]
) -> Dict[str, Tuple[str, Optional[Dict[str, List[str]]]]]:
    """用单次 cat-file --batch-check + 按唯一 blob OID 去重读取，返回 {ref: (VALID|MISSING|CORRUPT, data)}。"""
    out: Dict[str, Tuple[str, Optional[Dict[str, List[str]]]]] = {}
    if not refs:
        return out
    stdin_lines = "\n".join("%s:%s" % (r, BASELINE_RELPATH) for r in refs) + "\n"
    proc = _git(root, "cat-file", "--batch-check=%(objectname)\t%(objecttype)", stdin_text=stdin_lines)
    if proc is None or proc.returncode != 0:
        return {r: ("CORRUPT", None) for r in refs}
    lines = proc.stdout.splitlines()
    if len(lines) != len(refs):
        return {r: ("CORRUPT", None) for r in refs}

    ref_to_oid: Dict[str, str] = {}
    unique_oids: Set[str] = set()
    for ref, line in zip(refs, lines):
        if line.endswith(" missing") or line.endswith(" ambiguous"):
            out[ref] = ("MISSING", None)
        elif "\t" in line:
            oid, obj_type = line.split("\t", 1)
            if obj_type != "blob":
                out[ref] = ("CORRUPT", None)
            else:
                ref_to_oid[ref] = oid
                unique_oids.add(oid)
        else:
            out[ref] = ("CORRUPT", None)

    blob_cache: Dict[str, Tuple[str, Optional[Dict[str, List[str]]]]] = {}
    for oid in sorted(unique_oids):
        bproc = _git(root, "cat-file", "blob", oid)
        if bproc is None or bproc.returncode != 0:
            blob_cache[oid] = ("CORRUPT", None)
            continue
        try:
            parsed_b = normalize_baseline(json.loads(bproc.stdout), from_history=True)
            blob_cache[oid] = ("VALID", parsed_b)
        except (ValueError, SystemExit):
            blob_cache[oid] = ("CORRUPT", None)

    for ref, oid in ref_to_oid.items():
        out[ref] = blob_cache[oid]
    return out


def _check_auto_git_baseline(
    root: Path, baseline: Dict[str, List[str]]
) -> Tuple[bool, List[str], List[Tuple[str, Dict[str, List[str]]]]]:
    """在 git DAG 上按完整历史（禁 TREESAME 与浅克隆静默放行）逐父校验白名单单调不增。"""
    probe = _git(root, "rev-parse", "--is-inside-work-tree")
    if probe is None or probe.returncode != 0 or probe.stdout.strip() != "true":
        return True, [], []
    shallow_proc = _git(root, "rev-parse", "--is-shallow-repository")
    if shallow_proc is not None and shallow_proc.returncode == 0 and shallow_proc.stdout.strip() == "true":
        return False, ["当前仓库为浅克隆（shallow），提交历史不完整，拒绝放行白名单校验（请 unshallow 或显式传 --no-ref）"], []
    head_proc = _git(root, "rev-parse", "--verify", "--quiet", "HEAD")
    if head_proc is None or head_proc.returncode != 0:
        return True, [], []
    head_sha = head_proc.stdout.strip()

    missing_errors: List[str] = []
    growth_failures: List[Tuple[str, Dict[str, List[str]]]] = []

    log_proc = _git(
        root, "rev-list", "--full-history", "--parents", "--topo-order", "--reverse",
        "HEAD", "--", BASELINE_RELPATH,
    )
    if log_proc is None or log_proc.returncode != 0:
        return False, ["无法读取白名单的 git 提交历史（fail-closed）"], []

    dag_commits: List[Tuple[str, List[str]]] = []
    all_refs: Set[str] = {head_sha}
    for line in log_proc.stdout.splitlines():
        parts = [tok for tok in line.strip().split() if tok]
        if not parts:
            continue
        sha, parents = parts[0], parts[1:]
        dag_commits.append((sha, parents))
        all_refs.add(sha)
        all_refs.update(parents)

    states = _batch_baseline_states(root, sorted(all_refs))
    had_baseline: Dict[str, bool] = {}
    for sha, parents in dag_commits:
        st, b_c = states.get(sha, ("CORRUPT", None))
        any_parent_had = any(had_baseline.get(p, False) for p in parents)
        had_baseline[sha] = (st != "MISSING") or any_parent_had

        if st == "CORRUPT":
            missing_errors.append("提交 %s 处白名单 %s 损坏或不可解析" % (sha[:7], BASELINE_RELPATH))
            continue
        if st == "MISSING":
            if any_parent_had:
                missing_errors.append("提交 %s 删除了白名单 %s" % (sha[:7], BASELINE_RELPATH))
            continue
        # VALID
        assert b_c is not None
        for p in parents:
            pst, b_p = states.get(p, ("CORRUPT", None))
            if pst == "MISSING":
                if had_baseline.get(p, False):
                    missing_errors.append("提交 %s 在删除后重建了白名单 %s" % (sha[:7], BASELINE_RELPATH))
            elif pst == "VALID" and b_p is not None:
                c_growth = _diff(b_c, b_p)
                if c_growth:
                    growth_failures.append(("提交 %s (相对父 %s)" % (sha[:7], p[:7]), c_growth))

    head_st, head_data = states.get(head_sha, ("CORRUPT", None))
    any_history_had = any(had_baseline.values())
    if head_st == "CORRUPT":
        missing_errors.append("HEAD 处白名单 %s 损坏或不可解析" % BASELINE_RELPATH)
    elif head_st == "MISSING":
        if any_history_had:
            missing_errors.append("HEAD 缺失白名单 %s（此前提交已存在）" % BASELINE_RELPATH)
    elif head_st == "VALID" and head_data is not None:
        w_growth = _diff(baseline, head_data)
        if w_growth:
            growth_failures.append(("HEAD", w_growth))

    for cand in ("@{u}", "origin/main"):
        c_proc = _git(root, "cat-file", "-e", "%s:%s" % (cand, BASELINE_RELPATH))
        if c_proc is not None and c_proc.returncode == 0:
            anc_st, anc_data = _batch_baseline_states(root, [cand]).get(cand, ("CORRUPT", None))
            if anc_st != "VALID" or anc_data is None:
                missing_errors.append("对比基准 %s:%s 不可解析（拒绝跳过）" % (cand, BASELINE_RELPATH))
            else:
                anc_growth = _diff(baseline, anc_data)
                if anc_growth:
                    growth_failures.append((cand, anc_growth))
            break

    return (not missing_errors and not growth_failures), missing_errors, growth_failures


# ----------------------------------------------------------------------------
# 输出
# ----------------------------------------------------------------------------

def _print_entries(title: str, diff: Dict[str, List[str]], notes: Dict[str, Dict[str, str]]) -> None:
    total = sum(len(v) for v in diff.values())
    print("❌ %s（%d 条）：" % (title, total))
    for rule, items in diff.items():
        for e in items:
            note = notes.get(rule, {}).get(e, "")
            print("  [%s] %s%s" % (rule, e, ("    # " + note) if note else ""))


def run_check(root: Path, baseline_path: Path, ref: Optional[str], verbose: bool, listing: bool) -> int:
    res = scan_tree(root)
    actual = res.violations
    print("arch_check: 扫描 %d 个文件 / %d 个包 / %d 个组件，规则 %d 条" % (
        res.file_count, len(res.packages), len(set(res.components.values())), len(RULES)))
    ok = True
    if res.unknown_components:
        ok = False
        print("❌ 存在未登记分类的组件（请在 scripts/arch_check.py 的 component_of 登记后再提交）：")
        for c, files in sorted(res.unknown_components.items()):
            print("  %s  <- %s" % (c, ", ".join(files[:5]) + (" …" if len(files) > 5 else "")))
    if res.unsupported_refs:
        ok = False
        print("❌ 存在未支持或不可解析的站内包/符号引用（请修正源码或扩展检查器后再提交）：")
        for rel, msgs in sorted(res.unsupported_refs.items()):
            for msg in msgs:
                print("  %s: %s" % (rel, msg))

    baseline = load_baseline(baseline_path)
    new, stale = evaluate(actual, baseline)
    if listing:
        for rule in RULES:
            items = actual[rule]
            if not items and rule not in baseline:
                continue
            print("[%s] %s — 存量 %d（白名单 %d / 新增 %d）" % (
                rule, RULE_TITLES[rule], len(items), len(baseline[rule]), len(new.get(rule, []))))
            if rule == RULE_SCC:
                for comp, edges in zip(res.sccs, res.scc_edges):
                    print("    环(%d) 成员: %s（真实边 %d 条）" % (len(comp), ", ".join(comp), len(edges)))
            for e in items:
                tag = "白名单" if e in baseline[rule] else "新增"
                note = res.notes[rule].get(e, "")
                print("    [%s] %s%s" % (tag, e, ("    # " + note) if note else ""))
    else:
        for rule in RULES:
            print("  %-30s 存量 %3d（白名单 %3d / 新增 %d / 过时 %d）" % (
                rule, len(actual[rule]), len(baseline[rule]), len(new.get(rule, [])), len(stale.get(rule, []))))
        if verbose:
            for rule in RULES:
                for e in actual[rule]:
                    if e in baseline[rule]:
                        note = res.notes[rule].get(e, "")
                        print("    [白名单][%s] %s%s" % (rule, e, ("    # " + note) if note else ""))

    if new:
        ok = False
        _print_entries("新增违例（禁止；确属误报请修正规则并人工复审，不得扩白名单）", new, res.notes)
    if stale:
        ok = False
        _print_entries("白名单含过时条目（旧债已修复，请运行 `python3 scripts/arch_check.py --prune-baseline` 删减）",
                       stale, {})
    if ref is not None:
        auto_ok, missing_errors, auto_failures = _check_auto_git_baseline(root, baseline)
        if not auto_ok:
            ok = False
            for msg in missing_errors:
                print("❌ %s" % msg)
            for src_label, growth in auto_failures:
                _print_entries("白名单相对 %s 扩容（只减不增；禁止手工新增条目）" % src_label, growth, {})
        if ref != "auto":
            ref_baseline = _baseline_from_ref(root, ref)
            if ref_baseline is None:
                ok = False
                print("❌ 无法读取对比基准 %s:%s（拒绝静默跳过；如无历史基准请显式传 --no-ref）" % (ref, BASELINE_RELPATH))
            else:
                growth = _diff(baseline, ref_baseline)
                if growth:
                    ok = False
                    _print_entries("白名单相对 %s 扩容（只减不增；禁止手工新增条目）" % ref, growth, {})
    if ok:
        print("✅ arch_check 通过：无新增违例，白名单与现状一致")
    return 0 if ok else 1


# ----------------------------------------------------------------------------
# 自测
# ----------------------------------------------------------------------------

def _fixture(base: Path, files: Dict[str, str]) -> Path:
    root = base
    src = root.joinpath(*SRC_PARTS)
    for rel, body in files.items():
        pkg = ROOT_PKG + ("." + rel.rsplit("/", 1)[0].replace("/", ".") if "/" in rel else "")
        p = src / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text("package %s\n%s\n" % (pkg, body), encoding="utf-8")
    return root


_CYCLE_FILES = {
    "storage/Store.kt": "import cn.vectory.syncplayer.crypto.Scheme\nobject Store { fun s(): Scheme = Scheme }\n",
    "crypto/Scheme.kt": "import cn.vectory.syncplayer.data.model.Model\nobject Scheme { val m: Model? = null }\n",
    "data/model/Model.kt": "import cn.vectory.syncplayer.storage.Store\ndata class Model(val s: Store? = null)\n",
}
_CYCLE_EDGES = ["crypto -> data.model", "data.model -> storage", "storage -> crypto"]


def _t_new_violation(tmp: Path) -> None:
    fx = _fixture(tmp / "new", {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n\n"
            "enum class MediaKind { VIDEO }\n\nfun kindOf(item: BrowseItem): MediaKind = MediaKind.VIDEO\n"),
        "data/model/BrowseItem.kt": "data class BrowseItem(val kind: Int)\n",
    })
    actual = scan_tree(fx).violations
    assert actual[RULE_LAYERING] == ["domain/model/MediaKind.kt -> data.model.BrowseItem"], actual
    new, stale = evaluate(actual, empty_baseline())
    assert new and not stale, (new, stale)
    _report("新增违规报错", "空基线下 1 条 layering 新增违例 → 退出非零")


def _t_equal_swap(tmp: Path) -> None:
    fx = _fixture(tmp / "swap", {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.FolderStats\n\n"
            "enum class MediaKind { VIDEO }\n\nfun statsOf(s: FolderStats): Int = s.n\n"),
        "data/model/BrowseItem.kt": "data class BrowseItem(val kind: Int)\n",
        "data/model/FolderStats.kt": "data class FolderStats(val n: Int)\n",
    })
    actual = scan_tree(fx).violations
    baseline = empty_baseline()
    baseline[RULE_LAYERING] = ["domain/model/MediaKind.kt -> data.model.BrowseItem"]
    new, stale = evaluate(actual, baseline)
    assert new == {RULE_LAYERING: ["domain/model/MediaKind.kt -> data.model.FolderStats"]}, new
    assert stale == {RULE_LAYERING: ["domain/model/MediaKind.kt -> data.model.BrowseItem"]}, stale
    assert sum(len(v) for v in new.values()) == sum(len(v) for v in stale.values()) == 1
    _report("等量替换报错", "换一个目标符号（总数不变）→ 新增 1 + 过时 1，退出非零")


def _t_three_cycle(tmp: Path) -> None:
    fx = _fixture(tmp / "cycle3", _CYCLE_FILES)
    res = scan_tree(fx)
    assert res.violations[RULE_SCC] == _CYCLE_EDGES, res.violations[RULE_SCC]
    assert res.violations[RULE_LAYERING] == [], res.violations[RULE_LAYERING]
    assert len(res.sccs) == 1 and len(res.sccs[0]) == 3, res.sccs
    new, stale = evaluate(res.violations, empty_baseline())
    assert len(new[RULE_SCC]) == 3 and not stale
    _report("3 节点环报错", "storage → crypto → data.model → storage：3 条环边 + 1 个 3 节点 SCC，退出非零")


def _t_growth_and_stale(tmp: Path) -> None:
    res = scan_tree(_fixture(tmp / "growth", _CYCLE_FILES))
    actual = res.violations
    ref = empty_baseline()
    ref[RULE_SCC] = list(_CYCLE_EDGES)
    grown = empty_baseline()
    grown[RULE_SCC] = _CYCLE_EDGES + ["crypto -> storage"]  # 手工多写一条
    _, stale = evaluate(actual, grown)
    assert stale == {RULE_SCC: ["crypto -> storage"]}, stale
    growth = _diff(grown, ref)
    assert growth == {RULE_SCC: ["crypto -> storage"]}, growth
    try:
        normalize_baseline({"schema": 1, "rules": {"not_a_rule": ["x"]}})
        raise AssertionError("未知规则节应报错")
    except SystemExit:
        pass
    _report("白名单扩容/未清理过时条目报错", "多写 1 条 → 过时 1 + 相对 ref 扩容 1；未知规则节 → 拒绝加载")


def _t_prune_passes(tmp: Path) -> None:
    res = scan_tree(_fixture(tmp / "prune", _CYCLE_FILES))
    actual = res.violations
    baseline = empty_baseline()
    baseline[RULE_SCC] = _CYCLE_EDGES + ["crypto -> storage"]
    new, stale = evaluate(actual, baseline)
    assert stale and not new
    pruned = prune(baseline, actual)
    assert pruned == actual, (pruned, actual)
    new, stale = evaluate(actual, pruned)
    assert not new and not stale
    # 修复旧债：去掉 data.model → storage 一条边，环消失，白名单必须随之删减
    fixed_files = dict(_CYCLE_FILES)
    fixed_files["data/model/Model.kt"] = "data class Model(val s: Int = 0)\n"
    fixed = scan_tree(_fixture(tmp / "prune_fixed", fixed_files)).violations
    assert fixed[RULE_SCC] == [], fixed
    new, stale = evaluate(fixed, pruned)
    assert stale == {RULE_SCC: _CYCLE_EDGES} and not new, (new, stale)
    pruned2 = prune(pruned, fixed)
    assert pruned2 == empty_baseline()
    new, stale = evaluate(fixed, pruned2)
    assert not new and not stale
    _report("清理旧债通过", "prune 后通过；去掉一条环边后 3 条过时 → 再 prune → 全部通过")


def _t_parsing(tmp: Path) -> None:
    fx = _fixture(tmp / "parsing", {
        "domain/model/MediaKind.kt": (
            "// LegacySyncStoragePort cn.vectory.syncplayer.data.model.FolderStats\n"
            "/* cn.vectory.syncplayer.data.model.FolderStats /* 嵌套 */ */\n"
            "import cn.vectory.syncplayer.data.model.BrowseItem as Item\n"
            "enum class MediaKind { VIDEO }\n"
            "const val NOTE = \"cn.vectory.syncplayer.data.model.FolderStats\"\n"
            "const val TPL = \"x ${cn.vectory.syncplayer.data.model.FolderStats(1)} y\"\n"
            "fun kindOf(item: Item): MediaKind = MediaKind.VIDEO\n"
            "fun fqn(): cn.vectory.syncplayer.data.model.FolderStats? = null\n"
            "fun interface Consumer { fun accept(x: Int) }\n"
            "val (a, b) = 1 to 2\n"),
        "data/model/BrowseItem.kt": "data class BrowseItem(val kind: Int)\n",
        "data/model/FolderStats.kt": "data class FolderStats(val n: Int)\n",
        "sync/SyncEngine.kt": (
            "class SyncEngine(\n"
            "    private val port: SyncStoragePort = LegacySyncStoragePort(null),\n"
            "    private val vm: SyncPreviewViewModel? = null,\n"
            ")\n"),
        "sync/SyncStoragePort.kt": (
            "interface SyncStoragePort { fun x(): Int }\n\n"
            "/**\n * [LegacySyncStoragePort] 文档引用不计。\n */\n"
            "internal class LegacySyncStoragePort(private val store: Any?) : SyncStoragePort { override fun x() = 0 }\n\n"
            "class DualVolumeSyncStoragePort(private val store: Any?) : SyncStoragePort { override fun x() = 1 }\n"),
        "sync/SyncPreviewViewModel.kt": "class SyncPreviewViewModel { val progress = 1 }\n",
        "sync/SyncPreviewScreen.kt": (
            "import androidx.lifecycle.compose.collectAsStateWithLifecycle\n\n"
            "@Composable\n"
            "fun SyncPreviewScreen(viewModel: SyncPreviewViewModel) {\n"
            "    val progress by viewModel.progress.collectAsStateWithLifecycle()\n"
            "    SyncProgressCard(viewModel)\n"
            "}\n\n"
            "private fun SyncProgressCard(viewModel: SyncPreviewViewModel) {\n"
            "    val progress by viewModel.progress.collectAsStateWithLifecycle()\n"
            "}\n"),
        "browser/FooViewModel.kt": (
            "import dagger.Module\n@Module\nobject FooModule\n\n"
            "class FooViewModel {\n"
            "    val port = cn.vectory.syncplayer.sync.LegacySyncStoragePort(null)\n"
            "}\n"),
        "di/FooModule.kt": "import dagger.Module\n@Module\nobject FooDiModule\n",
        "browser/B.kt": "import cn.vectory.syncplayer.ui.components.X\nobject B { val x = X() }\n",
        "ui/components/X.kt": "import cn.vectory.syncplayer.browser.B\nobject X { val b = B() }\n",
        "sync/sftp/SftpFileClient.kt": "class SftpFileClient\n",
        "crypto/Scheme.kt": "object Scheme\n",
    })
    res = scan_tree(fx)
    v = res.violations
    # 功能包 → ui（共享组件）是合法方向；只有 ui.components → browser 是违例，环由双方各记一条边
    assert v[RULE_LAYERING] == [
        "domain/model/MediaKind.kt -> data.model.BrowseItem",
        "domain/model/MediaKind.kt -> data.model.FolderStats",
        "sync/SyncEngine.kt -> sync.SyncPreviewViewModel",
        "ui/components/X.kt -> browser.B",
    ], v[RULE_LAYERING]
    assert res.violations[RULE_SCC] == ["browser -> ui.components", "ui.components -> browser"], v[RULE_SCC]
    assert v[RULE_LEGACY_PORT] == ["browser/FooViewModel.kt", "sync/SyncEngine.kt"], v[RULE_LEGACY_PORT]
    assert res.notes[RULE_LEGACY_PORT]["browser/FooViewModel.kt"].endswith("fqn")
    assert res.notes[RULE_LEGACY_PORT]["sync/SyncEngine.kt"].endswith("same-package")
    assert v[RULE_MODULE_OUTSIDE_DI] == ["browser/FooViewModel.kt"], v[RULE_MODULE_OUTSIDE_DI]
    assert v[RULE_SCREEN_PROGRESS] == ["sync/SyncPreviewScreen.kt"], v[RULE_SCREEN_PROGRESS]
    c = res.components
    assert c["sync/SyncStoragePort.kt"] == "sync_port_impl" and c["sync/SyncPreviewScreen.kt"] == "sync_ui"
    assert c["sync/SyncEngine.kt"] == "sync_usecase" and c["sync/sftp/SftpFileClient.kt"] == "adapter_remote"
    assert c["crypto/Scheme.kt"] == "crypto"
    assert res.unknown_components == {}
    assert res.unsupported_refs == {}, res.unsupported_refs
    # 声明解析：数据类主构造属性、解构、fun interface 不产生伪声明
    pf = parse_file("data/model/BrowseItem.kt", "package cn.vectory.syncplayer.data.model\ndata class BrowseItem(val kind: Int)\n")
    assert [d[0] for d in pf.decls] == ["BrowseItem"], pf.decls
    pf = parse_file("domain/model/MediaKind.kt", (fx.joinpath(*SRC_PARTS) / "domain/model/MediaKind.kt").read_text(encoding="utf-8"))
    names = {d[0] for d in pf.decls}
    assert "Consumer" in names and "a" not in names and "b" not in names and "TPL" in names, names
    # 顶层 Composable 不直接订阅（只在子 Composable 订阅）→ 无违例
    fixed = _fixture(tmp / "parsing_fixed", {
        "sync/SyncPreviewScreen.kt": (
            "@Composable\n"
            "fun SyncPreviewScreen(viewModel: SyncPreviewViewModel) {\n"
            "    SyncProgressCard(viewModel.progress)\n"
            "}\n\n"
            "private fun SyncProgressCard(flow: Any) {\n"
            "    val progress by flow.progress.collectAsStateWithLifecycle()\n"
            "}\n"),
    })
    assert scan_tree(fixed).violations[RULE_SCREEN_PROGRESS] == []
    _report("解析覆盖", "别名 import/全限定/同包/模板表达式计入；注释/字符串/KDoc 忽略；@Module/progress 规则；2 节点环；组件分类")


def _t_parsing_edge_cases(tmp: Path) -> None:
    # 1) 星号导入 + 点号前换行多行 import + 带空白/反引号 FQN + 无类体 class + 非泛型 typealias
    fx = _fixture(tmp / "edges", {
        "browser/B.kt": (
            "import cn.vectory.syncplayer\n  .ui.components.*\n"
            "class EmptyB\n"
            "typealias BAlias = EmptyB\n"
            "object B { val c = EmptyComp(); val f = FooAlias }\n"),
        "ui/components/X.kt": (
            "import cn.vectory.syncplayer.browser.\n  EmptyB\n"
            "class EmptyComp\n"
            "typealias FooAlias = Int\n"
            "object X {\n"
            "    fun ref(): cn . vectory . syncplayer . browser . BAlias? = null\n"
            "    val bt = `cn`.vectory.syncplayer.data.model.Data()\n"
            "}\n"),
        "data/model/Data.kt": "class Data\n",
        # 2) @dagger.`Module`、@[dagger.`Module`]、@[InstallIn(...) dagger.Module]、@file:[Suppress("X") DaggerModule]、typealias 别名；@Other(includes=[Module::class]) / return@Module 不误报
        "sync/HiddenModule.kt": (
            "import dagger.Module as DaggerModule\n"
            "@file:[Suppress(\"X\") DaggerModule]\nobject HiddenModule\n"),
        "sync/BacktickModule.kt": "@dagger.`Module`\nobject BacktickModule\n",
        "di/AppAliases.kt": (
            "typealias AppModule = (@Marker<(Int) -> String> dagger.Module)\n"
            "typealias MultiLineMod = @Marker\n  dagger.Module\n"
            "typealias Factory = (dagger.Module)\n  -> Unit\n"),
        "sync/CrossAliasModule.kt": "import cn.vectory.syncplayer.di.AppModule\n@AppModule\nobject CrossAliasModule\n",
        "sync/MultiLineAliasModule.kt": "import cn.vectory.syncplayer.di.MultiLineMod\n@MultiLineMod\nobject MultiLineAliasModule\n",
        "sync/ExternalFactoryOk.kt": "import external.Factory\n@Factory\nobject ExternalFactoryOk\n",
        "sync/DiFactoryOk.kt": "import cn.vectory.syncplayer.di.Factory\n@Factory\nobject DiFactoryOk\n",
        "sync/ArrayModule.kt": "@[InstallIn(Any::class) dagger.`Module`]\nobject ArrayModule\n",
        "sync/TypeAliasModule.kt": "typealias LocalMod = dagger.Module\n@LocalMod\nobject TypeAliasModule\n",
        "sync/NotAModule.kt": (
            "annotation class Other(val includes: Array<Any>)\n"
            "class Module\n"
            "@Other(includes = [Module::class])\n"
            "object SafeHolder { fun f() { run Module@{ return@Module } } }\n"),
        # 3) 反引号函数名 + 第 2 个同名重载 + 多层嵌套泛型函数签名与安全调用 ?.collectAsStateWithLifecycle<List<Int>>()
        "sync/SyncPreviewViewModel.kt": "class SyncPreviewViewModel { val progress: Any? = null }\n",
        "sync/SyncPreviewScreen.kt": (
            "import androidx.lifecycle.compose.collectAsStateWithLifecycle as readProgress\n"
            "@Composable fun `SyncPreviewScreen`() = Unit\n"
            "@Composable\n"
            "fun <T : List<() -> Int>, U : (Int) -> Int> `SyncPreviewScreen`(vm: SyncPreviewViewModel) {\n"
            "    val p by (vm.progress)?.readProgress<List<Int>>()\n"
            "}\n"),
    })
    res = scan_tree(fx)
    assert res.unsupported_refs == {}, res.unsupported_refs
    assert "browser -> ui.components" in res.violations[RULE_SCC] and "ui.components -> browser" in res.violations[RULE_SCC], res.violations[RULE_SCC]
    assert "ui/components/X.kt -> browser.EmptyB" in res.violations[RULE_LAYERING], res.violations[RULE_LAYERING]
    assert "ui/components/X.kt -> browser.BAlias" in res.violations[RULE_LAYERING], res.violations[RULE_LAYERING]
    assert "ui/components/X.kt -> data.model.Data" in res.violations[RULE_LAYERING], res.violations[RULE_LAYERING]
    assert res.violations[RULE_MODULE_OUTSIDE_DI] == [
        "sync/ArrayModule.kt", "sync/BacktickModule.kt", "sync/CrossAliasModule.kt",
        "sync/HiddenModule.kt", "sync/MultiLineAliasModule.kt", "sync/TypeAliasModule.kt",
    ], res.violations[RULE_MODULE_OUTSIDE_DI]
    assert "sync/NotAModule.kt" not in res.violations[RULE_MODULE_OUTSIDE_DI]
    assert "sync/ExternalFactoryOk.kt" not in res.violations[RULE_MODULE_OUTSIDE_DI]
    assert "sync/DiFactoryOk.kt" not in res.violations[RULE_MODULE_OUTSIDE_DI]
    assert res.violations[RULE_SCREEN_PROGRESS] == ["sync/SyncPreviewScreen.kt"], res.violations[RULE_SCREEN_PROGRESS]

    # 3b) 表达式体 SyncPreviewScreen 后紧跟 private 子 Composable（内订阅 progress）不得越界误报；private @[Ann] 顶层不泄露
    fx_expr = _fixture(tmp / "edges_expr", {
        "sync/SyncPreviewViewModel.kt": "class SyncPreviewViewModel { val progress: Any = 1 }\n",
        "sync/SyncPreviewScreen.kt": (
            "import androidx.lifecycle.compose.collectAsStateWithLifecycle\n"
            "@Composable fun SyncPreviewScreen(vm: SyncPreviewViewModel) = SyncProgressCard(vm.progress)\n"
            "private @[Suppress(\"UNUSED\")] fun SyncProgressCard(flow: Any) {\n"
            "    val p by flow.progress.collectAsStateWithLifecycle()\n"
            "}\n"),
        "sync/SyncEngine.kt": "class SyncEngine { val x = SyncProgressCard(1) }\n",
    })
    res_expr = scan_tree(fx_expr)
    assert res_expr.violations[RULE_SCREEN_PROGRESS] == [], res_expr.violations[RULE_SCREEN_PROGRESS]
    assert res_expr.violations[RULE_LAYERING] == [], res_expr.violations[RULE_LAYERING]

    # 4) 同包扩展精准解析与接收者类型引用保护：
    #    - private fun String.screenExt() 不屏蔽 String?.screenExt()
    #    - private fun (() -> Unit).screenExt()（函数类型）不 fail-open 遮蔽 String.screenExt()
    #    - private fun String.shadowedExt() 真正遮蔽 String.shadowedExt()
    #    - fun PreviewUiState.engineExt() 与 fun <T : PreviewUiState> T.gExt() 不得被 decl_spans 掩码而漏掉 PreviewUiState 引用
    #    - 同包双文件同名不同接收者重载 (SyncEngine: Int.helper vs SyncPreviewScreen: String.helper) 不被覆盖漏报
    fx_nullable = _fixture(tmp / "edges_ext_nullable", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun String.screenExt(): Int = 0\n"
            "    fun bad(s: String?) = s.screenExt()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun String?.screenExt(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.screenExt" in scan_tree(fx_nullable).violations[RULE_LAYERING]

    fx_fn_recv = _fixture(tmp / "edges_ext_fn_recv", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun (() -> Unit).screenExt(): Int = 0\n"
            "    fun bad() = \"x\".screenExt()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun String.screenExt(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.screenExt" in scan_tree(fx_fn_recv).violations[RULE_LAYERING]

    fx_true_shadow = _fixture(tmp / "edges_ext_shadow", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun String.shadowedExt(): Int = 0\n"
            "    fun ok() = \"x\".shadowedExt()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun String.shadowedExt(): Int = 1\n",
    })
    assert scan_tree(fx_true_shadow).violations[RULE_LAYERING] == []

    fx_recv_type_ref = _fixture(tmp / "edges_recv_ref", {
        "sync/SyncPreviewScreen.kt": "class PreviewUiState\n",
        "sync/SyncEngine.kt": (
            "fun PreviewUiState.engineExt(): Int = 1\n"
            "fun <T : PreviewUiState> T.gExt(): Int = 2\n"),
    })
    assert "sync/SyncEngine.kt -> sync.PreviewUiState" in scan_tree(fx_recv_type_ref).violations[RULE_LAYERING]

    fx_overload = _fixture(tmp / "edges_overload", {
        "sync/SyncEngine.kt": "fun Int.helper(): Int = 0\nclass SyncEngine { fun bad() = \"x\".helper() }\n",
        "sync/SyncPreviewScreen.kt": "fun String.helper(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.helper" in scan_tree(fx_overload).violations[RULE_LAYERING]

    # 4b) 同接收者不同参数类型 (Int vs String) 不可互遮；同简化名不同包 (java.sql.Date vs java.util.Date) 不可互遮
    fx_param_overload = _fixture(tmp / "edges_param_overload", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun String.fetch(i: Int): Int = i\n"
            "    fun bad() = \"x\".fetch(\"y\")\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun String.fetch(s: String): Int = s.length\n",
    })
    assert "sync/SyncEngine.kt -> sync.fetch" in scan_tree(fx_param_overload).violations[RULE_LAYERING]

    fx_pkg_qual = _fixture(tmp / "edges_pkg_qual", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun java.sql.Date.dtExt(): Int = 0\n"
            "    fun bad(d: java.util.Date) = d.dtExt()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun java.util.Date.dtExt(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.dtExt" in scan_tree(fx_pkg_qual).violations[RULE_LAYERING]

    # 4c) 默认值里含比较 `<` (`flag: Boolean = 1 < 2, text: String`) 不吞逗号；星号导入同名 `Date` / 别名 `Outer.State` 不碰撞
    fx_default_lt = _fixture(tmp / "edges_default_lt", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun String.fetch(flag: Boolean): Int = 0\n"
            "    fun bad() = \"x\".fetch(false, \"y\")\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun String.fetch(flag: Boolean = 1 < 2, text: String = \"\"): Int = text.length\n",
    })
    assert "sync/SyncEngine.kt -> sync.fetch" in scan_tree(fx_default_lt).violations[RULE_LAYERING]

    fx_star_date = _fixture(tmp / "edges_star_date", {
        "sync/SyncEngine.kt": (
            "import java.util.*\n"
            "class SyncEngine {\n"
            "    private fun Date.dtExt(): Int = 0\n"
            "    fun bad(d: java.sql.Date) = d.dtExt()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "import java.sql.*\nfun Date.dtExt(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.dtExt" in scan_tree(fx_star_date).violations[RULE_LAYERING]

    fx_outer_alias = _fixture(tmp / "edges_outer_alias", {
        "sync/SyncEngine.kt": (
            "import java.lang.Thread as Outer\n"
            "class SyncEngine {\n"
            "    private fun Outer.State.ext(): Int = 0\n"
            "    fun bad(s: Any): Int = \"a\".let { s.ext() }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "import java.util.concurrent.Future as Outer\n"
            "fun Outer.State.ext(): Int = 1\n"),
    })
    assert "sync/SyncEngine.kt -> sync.ext" in scan_tree(fx_outer_alias).violations[RULE_LAYERING]

    # 4d) 默认值里的可空泛型强转 `null as Pair<Int, String>?`、同包 `Known` 无误报、不同星号导入的 `Outer.State` 不碰撞
    fx_cast_default = _fixture(tmp / "edges_cast_default", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun String.fetch(pair: Pair<Int, String>? = null as Pair<Int, String>?, text: String = \"\"): Int = 0\n"
            "    fun ok() = \"x\".fetch(null, \"y\")\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "fun String.fetch(pair: Pair<Int, String>? = null as Pair<Int, String>?, text: String = \"\"): Int = 1\n"),
    })
    assert scan_tree(fx_cast_default).violations[RULE_LAYERING] == []

    fx_same_pkg_known = _fixture(tmp / "edges_same_pkg_known", {
        "sync/KnownTypes.kt": "class Known\n",
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun Known.helper(): Int = 0\n"
            "    fun ok(k: Known) = k.helper()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun Known.helper(): Int = 1\n",
    })
    assert scan_tree(fx_same_pkg_known).violations[RULE_LAYERING] == []

    fx_star_outer = _fixture(tmp / "edges_star_outer", {
        "sync/SyncEngine.kt": (
            "import java.lang.*\n"
            "class SyncEngine {\n"
            "    private fun Outer.State.ext(): Int = 0\n"
            "    fun bad(s: Any): Int = \"a\".let { s.ext() }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "import java.util.*\n"
            "fun Outer.State.ext(): Int = 1\n"),
    })
    assert "sync/SyncEngine.kt -> sync.ext" in scan_tree(fx_star_outer).violations[RULE_LAYERING]

    # 4e) 第 7 轮边界：默认值泛型函数类型调用 `pick<(size: Int) -> String, Int>()`、全限定 `dagger.Lazy<String>` vs 显式 import、同包显式 import `Known`
    fx_generic_call_default = _fixture(tmp / "edges_generic_call_default", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun String.fetch(x: Any = pick<(size: Int) -> String, Int>(), text: String = \"\"): Int = 0\n"
            "    fun ok() = \"x\".fetch(1, \"y\")\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "fun String.fetch(x: Any = pick<(size: Int) -> String, Int>(), text: String = \"\"): Int = 1\n"),
    })
    assert scan_tree(fx_generic_call_default).violations[RULE_LAYERING] == []

    fx_fqn_vs_import = _fixture(tmp / "edges_fqn_vs_import", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.helper(): Int = 0\n"
            "    fun ok(l: dagger.Lazy<String>) = l.helper()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "import dagger.Lazy\nfun Lazy<String>.helper(): Int = 1\n",
    })
    assert scan_tree(fx_fqn_vs_import).violations[RULE_LAYERING] == []

    fx_same_pkg_import = _fixture(tmp / "edges_same_pkg_import", {
        "sync/KnownTypes.kt": "class Known\n",
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun Known.helper(): Int = 0\n"
            "    fun ok(k: Known) = k.helper()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "import cn.vectory.syncplayer.sync.Known\nfun Known.helper(): Int = 1\n",
    })
    assert scan_tree(fx_same_pkg_import).violations[RULE_LAYERING] == []

    # 4f) 第 8 轮边界：局部变量遮蔽小写全限定 `dagger.Lazy`、接收者函数类型 `typealias`、`pick<...> { 7 }` 尾随 lambda 默认值
    fx_local_dagger = _fixture(tmp / "edges_local_dagger", {
        "sync/SyncEngine.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "class SyncEngine {\n"
            "    object dagger { class Lazy }\n"
            "    private fun dagger.Lazy.helper(): Int = 0\n"
            "    fun bad(x: Any) = \"a\".let { (x as ExternalLazy).helper() }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "fun ExternalLazy.helper(): Int = 1\n"),
    })
    assert "sync/SyncEngine.kt -> sync.helper" in scan_tree(fx_local_dagger).violations[RULE_LAYERING]

    fx_recv_fn_alias = _fixture(tmp / "edges_recv_fn_alias", {
        "sync/Types.kt": (
            "typealias RecvFactory1 = dagger.Module.() -> Unit\n"
            "typealias RecvFactory2 = (dagger.Module).() -> Unit\n"
            "annotation class RecvFactory1\n"
            "annotation class RecvFactory2\n"),
        "sync/Safe.kt": "@RecvFactory1\n@RecvFactory2\nobject Safe\n",
    })
    assert scan_tree(fx_recv_fn_alias).violations[RULE_MODULE_OUTSIDE_DI] == []

    fx_trailing_lambda_default = _fixture(tmp / "edges_trailing_lambda_default", {
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    private fun String.fetch(x: Any = pick<(size: Int) -> String, Int> { 7 }, text: String = \"\"): Int = 0\n"
            "    fun ok() = \"x\".fetch(1, \"y\")\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "fun String.fetch(x: Any = pick<(size: Int) -> String, Int> { 7 }, text: String = \"\"): Int = 1\n"),
    })
    assert scan_tree(fx_trailing_lambda_default).violations[RULE_LAYERING] == []

    # 4g) 第 9 轮边界：嵌套 object dagger 优先于同包顶层 object dagger；无关 stdlib star import 与兄弟类声明不误报；suspend(dagger.Module).() -> Unit 无误报
    fx_nested_beats_pkg = _fixture(tmp / "edges_nested_beats_pkg", {
        "sync/PkgDagger.kt": "object dagger { class Lazy }\n",
        "sync/SyncEngine.kt": (
            "class SyncEngine {\n"
            "    object dagger { class Lazy }\n"
            "    private fun dagger.Lazy.helper(): Int = 0\n"
            "    fun bad(x: cn.vectory.syncplayer.sync.dagger.Lazy) = x.helper()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy.helper(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.helper" in scan_tree(fx_nested_beats_pkg).violations[RULE_LAYERING]

    fx_star_stdlib_dagger = _fixture(tmp / "edges_star_stdlib_dagger", {
        "sync/SyncEngine.kt": (
            "import java.time.*\n"
            "class Other { object dagger { class Lazy } }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy.helper(): Int = 0\n"
            "    fun ok(l: dagger.Lazy) = l.helper()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy.helper(): Int = 1\n",
    })
    assert scan_tree(fx_star_stdlib_dagger).violations[RULE_LAYERING] == []

    fx_suspend_nospace_alias = _fixture(tmp / "edges_suspend_nospace_alias", {
        "sync/Aliases.kt": (
            "typealias suspend = dagger.Module\n"
            "typealias RecvFactory6 = suspend(dagger.Module).() -> Unit\n"
            "annotation class RecvFactory6\n"),
        "sync/Safe.kt": "@RecvFactory6\nobject Safe\n",
    })
    assert scan_tree(fx_suspend_nospace_alias).violations[RULE_MODULE_OUTSIDE_DI] == []

    # 4h) 第 10 轮边界：同文件 private object dagger、`kotlinx.fixture.*` 星号导入、`suspend\n  dagger.Module.() -> Unit` 换行
    fx_private_file_dagger = _fixture(tmp / "edges_private_file_dagger", {
        "sync/SyncEngine.kt": (
            "private object dagger { class Lazy }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy.auditHelper(): Int = 0\n"
            "    fun bad(x: Any) = \"a\".let { x.auditHelper() }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy.auditHelper(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_private_file_dagger).violations[RULE_LAYERING]

    fx_kotlinx_star = _fixture(tmp / "edges_kotlinx_star", {
        "sync/SyncEngine.kt": (
            "import kotlinx.fixture.*\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy.auditHelper(): Int = 0\n"
            "    fun bad(x: Any) = \"a\".let { x.auditHelper() }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy.auditHelper(): Int = 1\n",
    })
    assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_kotlinx_star).violations[RULE_LAYERING]

    fx_suspend_multiline = _fixture(tmp / "edges_suspend_multiline", {
        "sync/Uses.kt": (
            "typealias suspend = dagger.Module\n"
            "typealias RecvFactory7 = suspend\n  dagger.Module.() -> Unit\n"
            "annotation class RecvFactory7\n"
            "@RecvFactory7\nobject Safe\n"),
    })
    assert scan_tree(fx_suspend_multiline).violations[RULE_MODULE_OUTSIDE_DI] == []

    # 4i) 第 11 轮边界：文件私有接收者直接构造调用不误报；无关 `kotlinx.coroutines.flow.*` 不误报；`suspend data.() -> Unit` 与换行写法不误报
    fx_private_local_call = _fixture(tmp / "edges_private_local_call", {
        "sync/SyncEngine.kt": (
            "private object dagger { class Lazy<T> }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
            "    fun ok() = dagger.Lazy<String>().auditHelper()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy<String>.auditHelper(): Int = 1\n",
    })
    assert scan_tree(fx_private_local_call).violations[RULE_LAYERING] == []

    fx_kotlinx_coroutines_star = _fixture(tmp / "edges_kotlinx_coroutines_star", {
        "sync/SyncEngine.kt": (
            "import kotlinx.coroutines.flow.*\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
            "    fun ok(l: dagger.Lazy<String>) = l.auditHelper()\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy<String>.auditHelper(): Int = 1\n",
    })
    assert scan_tree(fx_kotlinx_coroutines_star).violations[RULE_LAYERING] == []

    fx_suspend_data = _fixture(tmp / "edges_suspend_data", {
        "sync/Uses.kt": (
            "class data\n"
            "typealias suspend = dagger.Module\n"
            "typealias RecvData1 = suspend data.() -> Unit\n"
            "typealias RecvData2 = suspend\n  data.() -> Unit\n"
            "annotation class RecvData1\n"
            "annotation class RecvData2\n"
            "@RecvData1\n@RecvData2\nobject Safe\n"),
    })
    assert scan_tree(fx_suspend_data).violations[RULE_MODULE_OUTSIDE_DI] == []

    # 4j) 第 12 轮边界：形参/局部变量 `dagger: Factory` 遮蔽同文件 `private object dagger` 时，不得漏报跨文件调用
    fx_param_shadows_private_obj = _fixture(tmp / "edges_param_shadows_private_obj", {
        "sync/SyncEngine.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "private object dagger { class Lazy<T> }\n"
            "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
            "    fun bad(dagger: Factory): Int = dagger.Lazy<String>().auditHelper()\n"
            "    fun badBlock(dagger: Factory): Int {\n"
            "        return dagger.Lazy<String>().auditHelper()\n"
            "    }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
    })
    assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_param_shadows_private_obj).violations[RULE_LAYERING]

    # 4k) 第 13 轮边界：表达式体内 `run { ... }`、返回 `() -> Int` 块体函数、解构 lambda/val、调用圆括号内 lambda local val；以及前向声明顺序与 `when (dagger)` 不误报
    fx_expr_run_shadow = _fixture(tmp / "edges_expr_run_shadow", {
        "sync/SyncEngine.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "private object dagger { class Lazy<T> }\n"
            "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
            "    fun bad(dagger: Factory): Int = run { dagger.Lazy<String>().auditHelper() }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
    })
    assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_expr_run_shadow).violations[RULE_LAYERING]

    fx_ret_fn_shadow = _fixture(tmp / "edges_ret_fn_shadow", {
        "sync/SyncEngine.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "private object dagger { class Lazy<T> }\n"
            "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
            "    fun bad(dagger: Factory): () -> Int { val x = dagger.Lazy<String>().auditHelper(); return { x } }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": (
            "import dagger.Lazy as ExternalLazy\n"
            "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
    })
    assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_ret_fn_shadow).violations[RULE_LAYERING]

    for idx_case, body_line in enumerate([
        "fun bad1(b: Box) = b.let { (dagger) -> dagger.Lazy<String>().auditHelper() }",
        "fun bad2(b: Box): Int { val (dagger) = b; return dagger.Lazy<String>().auditHelper() }",
        "fun bad3(f: Factory): Int = listOf(run { val dagger = f; dagger.Lazy<String>().auditHelper() }).first()",
    ]):
        fx_d = _fixture(tmp / ("edges_destructure_%d" % idx_case), {
            "sync/SyncEngine.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "private object dagger { class Lazy<T> }\n"
                "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
                "data class Box(val f: Factory)\n"
                "class SyncEngine {\n"
                "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
                "    " + body_line + "\n"
                "}\n"),
            "sync/SyncPreviewScreen.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
        })
        assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_d).violations[RULE_LAYERING]

    fx_before_local_val_and_when_ok = _fixture(tmp / "edges_before_val_and_when_ok", {
        "sync/SyncEngine.kt": (
            "private object dagger { class Lazy<T> }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
            "    fun ok1(): Int {\n"
            "        val before = dagger.Lazy<String>().auditHelper()\n"
            "        val dagger = 1\n"
            "        return before + dagger\n"
            "    }\n"
            "    fun ok2(): Int = when (dagger) {\n"
            "        else -> dagger.Lazy<String>().auditHelper()\n"
            "    }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy<String>.auditHelper(): Int = 1\n",
    })
    assert scan_tree(fx_before_local_val_and_when_ok).violations[RULE_LAYERING] == []

    # 4l) 第 14 轮 12 项完整词法作用域矩阵（catch/constructor/constructor委托/when val/when后不泄漏/init/local RHS不自遮/局部expr不泄漏/非属性主构造不泄漏到方法与expr方法/默认实参前序可见与后序不可见/private constructor 识别）
    round14_should_flag = [
        ("r14_catch", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun bad() { try {} catch (dagger: Throwable) { dagger.Lazy<String>().auditHelper() } }\n}"),
        ("r14_ctor_body", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    constructor(dagger: Factory) { dagger.Lazy<String>().auditHelper() }\n}"),
        ("r14_ctor_deleg", "class SyncEngine(x: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    constructor(dagger: Factory) : this(dagger.Lazy<String>().auditHelper())\n}"),
        ("r14_when_val", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun bad(f: Factory) = when (val dagger = f) { else -> dagger.Lazy<String>().auditHelper() }\n}"),
        ("r14_init_ctor_param", "class SyncEngine(dagger: Factory) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    init { dagger.Lazy<String>().auditHelper() }\n}"),
        ("r14_default_prev_fun", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun bad(dagger: Factory, x: Any = dagger.Lazy<String>().auditHelper()) = x\n}"),
        ("r14_default_prev_cls", "class SyncEngine(dagger: Factory, x: Any = dagger.Lazy<String>().auditHelper()) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n}"),
        ("r14_set_param", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    var p: Factory = TODO()\n        set(dagger) { dagger.Lazy<String>().auditHelper() }\n}"),
    ]
    for cname, body in round14_should_flag:
        fx_r = _fixture(tmp / cname, {
            "sync/SyncEngine.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "private object dagger { class Lazy<T> }\n"
                "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
                + body + "\n"),
            "sync/SyncPreviewScreen.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
        })
        assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_r).violations[RULE_LAYERING], cname

    round14_should_pass = [
        ("r14_when_val_no_leak", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok(g: Int): Int { when (val dagger = g) { else -> Unit }; return dagger.Lazy<String>().auditHelper() }\n}"),
        ("r14_local_val_self_rhs", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok(): Int { val dagger = dagger.Lazy<String>().auditHelper(); return dagger }\n}"),
        ("r14_local_expr_no_leak", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok(): Int { fun local(dagger: Int) = 1\n return dagger.Lazy<String>().auditHelper() }\n}"),
        ("r14_nonprop_ctor_method", "class SyncEngine(dagger: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok() { dagger.Lazy<String>().auditHelper() }\n}"),
        ("r14_nonprop_ctor_expr_method", "class SyncEngine(dagger: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok() = dagger.Lazy<String>().auditHelper()\n}"),
        ("r14_priv_ctor_no_leak", "class SyncEngine private constructor(dagger: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok() { dagger.Lazy<String>().auditHelper() }\n}"),
        ("r14_default_later_param", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok(x: Any = dagger.Lazy<String>().auditHelper(), dagger: Any = 1) = x\n}"),
        ("r14_non_inner_nested", "class Outer(val dagger: Any) { class Nested { private fun dagger.Lazy<String>.auditHelper(): Int = 0; fun ok() = dagger.Lazy<String>().auditHelper() } }"),
    ]
    for cname, body in round14_should_pass:
        fx_p = _fixture(tmp / cname, {
            "sync/SyncEngine.kt": "private object dagger { class Lazy<T> }\n" + body + "\n",
            "sync/SyncPreviewScreen.kt": "fun dagger.Lazy<String>.auditHelper(): Int = 1\n",
        })
        assert scan_tree(fx_p).violations[RULE_LAYERING] == [], cname

    # 4m) 第 15 轮边界：init 内局部 block/expr fun 捕获主构造参数；属性初始化 lambda 紧接表达式体 fun；多行 `if (true)\n`；分行与注解显式主构造器；无花括号 `for`
    round15_should_flag = [
        ("r15_init_local_block_fun", "class SyncEngine(dagger: Factory) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    init { fun capture(): Int { return dagger.Lazy<String>().auditHelper() }; capture() }\n}"),
        ("r15_init_local_expr_fun", "class SyncEngine(dagger: Factory) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    init { fun capture() = dagger.Lazy<String>().auditHelper(); capture() }\n}"),
        ("r15_prop_lambda_after_expr_fun", "class SyncEngine(dagger: Factory) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun helper() = 1\n    val fn = { dagger.Lazy<String>().auditHelper() }\n}"),
        ("r15_multiline_if_expr_fun", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun bad(dagger: Factory): Int = if (true)\n        dagger.Lazy<String>().auditHelper() else 0\n}"),
        ("r15_annotated_primary_ctor", "class SyncEngine @Deprecated(\"demo\") constructor(dagger: Factory) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    val x = dagger.Lazy<String>().auditHelper()\n}"),
        ("r15_braceless_for", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun bad(factories: List<Factory>): Int {\n        var total = 0\n        for (dagger in factories) total += dagger.Lazy<String>().auditHelper()\n        return total\n    }\n}"),
    ]
    for cname, body in round15_should_flag:
        fx_r15 = _fixture(tmp / cname, {
            "sync/SyncEngine.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "private object dagger { class Lazy<T> }\n"
                "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
                + body + "\n"),
            "sync/SyncPreviewScreen.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
        })
        assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_r15).violations[RULE_LAYERING], cname

    round15_should_pass = [
        ("r15_multiline_if_val_rhs", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok(): Int {\n        val dagger = if (true)\n            dagger.Lazy<String>().auditHelper() else 0\n        return dagger\n    }\n}"),
        ("r15_multiline_primary_ctor_no_leak", "class SyncEngine\n    private constructor(dagger: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok() = dagger.Lazy<String>().auditHelper()\n}"),
    ]
    for cname, body in round15_should_pass:
        fx_p15 = _fixture(tmp / cname, {
            "sync/SyncEngine.kt": "private object dagger { class Lazy<T> }\n" + body + "\n",
            "sync/SyncPreviewScreen.kt": "fun dagger.Lazy<String>.auditHelper(): Int = 1\n",
        })
        assert scan_tree(fx_p15).violations[RULE_LAYERING] == [], cname

    # 4n) 第 16 轮边界：块体 getter (`get() { ... }`) 不泄漏主构造参数；`@Deprecated(message = ...)` 与 `<T : Any>` 主构造；`if (true)\n\n branch` 空行延续
    round16_should_flag = [
        ("r16_blank_line_if_expr", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun bad(dagger: Factory): Int = if (true)\n\n        dagger.Lazy<String>().auditHelper() else 0\n}"),
    ]
    for cname, body in round16_should_flag:
        fx_r16 = _fixture(tmp / cname, {
            "sync/SyncEngine.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "private object dagger { class Lazy<T> }\n"
                "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
                + body + "\n"),
            "sync/SyncPreviewScreen.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
        })
        assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_r16).violations[RULE_LAYERING], cname

    round16_should_pass = [
        ("r16_block_getter_no_leak", "class SyncEngine(dagger: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    val result: Int get() { return dagger.Lazy<String>().auditHelper() }\n}"),
        ("r16_named_arg_ann_ctor", "class SyncEngine @Deprecated(message = \"demo\") constructor(dagger: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok() = dagger.Lazy<String>().auditHelper()\n}"),
        ("r16_generic_bound_ctor", "class SyncEngine<T : Any> private constructor(dagger: Any) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok() = dagger.Lazy<String>().auditHelper()\n}"),
        ("r16_blank_line_if_val_rhs", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun ok(): Int {\n        val dagger = if (true)\n\n            dagger.Lazy<String>().auditHelper() else 0\n        return dagger\n    }\n}"),
    ]
    for cname, body in round16_should_pass:
        fx_p16 = _fixture(tmp / cname, {
            "sync/SyncEngine.kt": "private object dagger { class Lazy<T> }\n" + body + "\n",
            "sync/SyncPreviewScreen.kt": "fun dagger.Lazy<String>.auditHelper(): Int = 1\n",
        })
        assert scan_tree(fx_p16).violations[RULE_LAYERING] == [], cname

    # 4o) 第 17 轮边界：普通 `fun get(dagger: Factory) { ... }`（顶层与成员）不误当 getter；`val r = get() { ... }` 初始化尾随 lambda 保留主构造普通参数
    round17_should_flag = [
        ("r17_member_fun_get", "class SyncEngine {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun get(dagger: Factory) { dagger.Lazy<String>().auditHelper() }\n}"),
        ("r17_top_fun_get", "private fun dagger.Lazy<String>.auditHelper(): Int = 0\nfun get(dagger: Factory) { dagger.Lazy<String>().auditHelper() }"),
        ("r17_val_init_get_lambda", "class SyncEngine(dagger: Factory) {\n    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n    fun get(block: () -> Int): Int = block()\n    val result = get() { dagger.Lazy<String>().auditHelper() }\n}"),
    ]
    for cname, body in round17_should_flag:
        fx_r17 = _fixture(tmp / cname, {
            "sync/SyncEngine.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "private object dagger { class Lazy<T> }\n"
                "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
                + body + "\n"),
            "sync/SyncPreviewScreen.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
        })
        assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_r17).violations[RULE_LAYERING], cname

    fx_r18_get_after_expr_fun = _fixture(tmp / "r18_get_after_expr_fun", {
        "sync/SyncEngine.kt": (
            "private object dagger { class Lazy<T> }\n"
            "class SyncEngine {\n"
            "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
            "    fun get(block: () -> Int): Int = block()\n"
            "    fun probe(): Int {\n"
            "        fun unrelated(dagger: Int) = dagger\n"
            "        return get() { dagger.Lazy<String>().auditHelper() }\n"
            "    }\n"
            "}\n"),
        "sync/SyncPreviewScreen.kt": "fun dagger.Lazy<String>.auditHelper(): Int = 1\n",
    })
    assert scan_tree(fx_r18_get_after_expr_fun).violations[RULE_LAYERING] == []

    for r19_name, r19_body in [
        ("r19_generic_bound_fn_get", "fun <T : (Int) -> Unit> get(dagger: Factory, value: T) {\n    dagger.Lazy<String>().auditHelper()\n}"),
        ("r19_generic_bound_fn_set", "fun <T : (Int) -> Unit> set(dagger: Factory, value: T) {\n    dagger.Lazy<String>().auditHelper()\n}"),
        ("r19_fn_recv_get", "fun ((Int) -> Unit).get(dagger: Factory) {\n    dagger.Lazy<String>().auditHelper()\n}"),
    ]:
        fx_r19 = _fixture(tmp / r19_name, {
            "sync/SyncEngine.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "private object dagger { class Lazy<T> }\n"
                "interface Factory { fun <T> Lazy(): ExternalLazy<T> }\n"
                "class SyncEngine {\n"
                "    private fun dagger.Lazy<String>.auditHelper(): Int = 0\n"
                "    " + r19_body + "\n"
                "}\n"),
            "sync/SyncPreviewScreen.kt": (
                "import dagger.Lazy as ExternalLazy\n"
                "fun ExternalLazy<String>.auditHelper(): Int = 1\n"),
        })
        assert "sync/SyncEngine.kt -> sync.auditHelper" in scan_tree(fx_r19).violations[RULE_LAYERING], r19_name

    # 5) 不可解析的站内包引用必须显式报错（scan_tree.unsupported_refs 非空）
    fx_bad = _fixture(tmp / "edges_bad", {
        "domain/Bad.kt": "import cn.vectory.syncplayer.missing.pkg.*\nclass Bad\n",
    })
    res_bad = scan_tree(fx_bad)
    assert "domain/Bad.kt" in res_bad.unsupported_refs, res_bad.unsupported_refs
    _report("语法边界与别名加固", "注解数组/反引号函数名与重载/可空与函数接收者/接收者引用保护/同名重载索引均覆盖")


def _t_playback_component(tmp: Path) -> None:
    # playback = 查看器契约层（队列 / 撤销）：自身只可引用 domain；
    # browser / player / imageviewer / navigation / di → playback 是合法方向
    fx = _fixture(tmp / "playback", {
        "domain/sync/SyncException.kt": "class SyncException(val code: Int)\n",
        "playback/actions/PlaybackUndo.kt": (
            "import cn.vectory.syncplayer.domain.sync.SyncException\n\n"
            "interface PlaybackUndo\n\n"
            "sealed class UndoResult { data class Failed(val error: SyncException) : UndoResult() }\n"),
        "browser/UndoDeleteUseCase.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "class UndoDeleteUseCase : PlaybackUndo\n"),
        "player/PlayerViewModel.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "class PlayerViewModel(private val undo: PlaybackUndo)\n"),
        "imageviewer/ImageViewerViewModel.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "class ImageViewerViewModel(private val undo: PlaybackUndo)\n"),
        "navigation/AppNavHost.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "fun host(undo: PlaybackUndo) = Unit\n"),
        "di/PlaybackUndoModule.kt": (
            "import dagger.Module\nimport cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "@Module\nobject PlaybackUndoModule\n"),
    })
    res = scan_tree(fx)
    assert res.violations == empty_baseline(), res.violations
    assert res.components["playback/actions/PlaybackUndo.kt"] == "playback", res.components
    assert res.unknown_components == {}, res.unknown_components
    # 反向一律违例：domain / ui / sync_usecase → playback；playback → browser（与 browser → playback 成环）
    fx_bad = _fixture(tmp / "playback_bad", {
        "domain/sync/SyncException.kt": "class SyncException(val code: Int)\n",
        "playback/actions/PlaybackUndo.kt": (
            "import cn.vectory.syncplayer.domain.sync.SyncException\n"
            "import cn.vectory.syncplayer.browser.UndoDeleteUseCase\n\n"
            "interface PlaybackUndo\n\n"
            "sealed class UndoResult { data class Failed(val error: SyncException) : UndoResult() }\n\n"
            "fun owner(): UndoDeleteUseCase? = null\n"),
        "browser/UndoDeleteUseCase.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "class UndoDeleteUseCase : PlaybackUndo\n"),
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "enum class MediaKind { VIDEO }\n\nfun undoOf(u: PlaybackUndo): PlaybackUndo = u\n"),
        "ui/components/X.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "object X { val undo: PlaybackUndo? = null }\n"),
        "sync/SyncEngine.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "class SyncEngine(val undo: PlaybackUndo)\n"),
        "settings/SyncSourceEditScreen.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "fun editScreen(undo: PlaybackUndo) = Unit\n"),
        "audio/AudioFocus.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "object AudioFocus { val undo: PlaybackUndo? = null }\n"),
        "MainActivity.kt": (
            "import cn.vectory.syncplayer.playback.actions.PlaybackUndo\n\n"
            "fun activity(undo: PlaybackUndo) = Unit\n"),
    })
    res_bad = scan_tree(fx_bad)
    assert sorted(res_bad.violations[RULE_LAYERING]) == sorted([
        "domain/model/MediaKind.kt -> playback.actions.PlaybackUndo",
        "playback/actions/PlaybackUndo.kt -> browser.UndoDeleteUseCase",
        "sync/SyncEngine.kt -> playback.actions.PlaybackUndo",
        "ui/components/X.kt -> playback.actions.PlaybackUndo",
        # settings 不是查看方；app_root / audio 无独立分层，但也只禁 playback
        "settings/SyncSourceEditScreen.kt -> playback.actions.PlaybackUndo",
        "audio/AudioFocus.kt -> playback.actions.PlaybackUndo",
        "MainActivity.kt -> playback.actions.PlaybackUndo",
    ]), res_bad.violations[RULE_LAYERING]
    assert res_bad.violations[RULE_SCC] == ["browser -> playback.actions", "playback.actions -> browser"], res_bad.violations[RULE_SCC]
    _report("playback 组件", "playback 仅可引用 domain；browser/player/imageviewer/navigation/di → playback 合法；"
                             "domain/ui/sync_usecase/settings/app_root/audio → playback 与 playback → browser 逐条违例")


def _t_sync_app_root(tmp: Path) -> None:
    # sync 不命名装配根：sync_usecase / sync_port_impl / adapter_remote / sync_ui → app_root 一律违例；
    # 装配根反过来引用 sync、以及 di 引用装配根（组合根方向）都合法
    fx = _fixture(tmp / "sync_app_root", {
        "MainActivity.kt": "class MainActivity\n",
        "di/SyncModule.kt": (
            "import cn.vectory.syncplayer.MainActivity\nimport cn.vectory.syncplayer.sync.SyncContentIntentFactory\n\n"
            "@Module\nobject SyncModule\n"),
        "sync/SyncContentIntentFactory.kt": "fun interface SyncContentIntentFactory\n",
        "sync/SyncService.kt": "class SyncService(private val factory: SyncContentIntentFactory)\n",
        "browser/BrowserScreen.kt": "import cn.vectory.syncplayer.MainActivity\n\nfun screen(a: MainActivity) = Unit\n",
    })
    res = scan_tree(fx)
    assert res.violations == empty_baseline(), res.violations
    assert res.unknown_components == {}, res.unknown_components
    fx_bad = _fixture(tmp / "sync_app_root_bad", {
        "MainActivity.kt": "class MainActivity\n",
        "sync/SyncService.kt": (
            "import cn.vectory.syncplayer.MainActivity\n\n"
            "class SyncService(private val activity: MainActivity? = null)\n"),
        "sync/DualVolumeSyncStoragePort.kt": (
            "import cn.vectory.syncplayer.MainActivity\n\n"
            "class DualVolumeSyncStoragePort(private val activity: MainActivity? = null)\n"),
        "sync/SyncEngine.kt": "fun activityRef(): cn.vectory.syncplayer.MainActivity? = null\n",
        "sync/smb/SmbFileClient.kt": "import cn.vectory.syncplayer.MainActivity\n\nfun client(a: MainActivity) = Unit\n",
        "sync/SyncPreviewScreen.kt": "import cn.vectory.syncplayer.MainActivity\n\nfun screen(a: MainActivity) = Unit\n",
    })
    res_bad = scan_tree(fx_bad)
    assert sorted(res_bad.violations[RULE_LAYERING]) == sorted([
        "sync/SyncPreviewScreen.kt -> MainActivity",
        "sync/SyncEngine.kt -> MainActivity",
        "sync/SyncService.kt -> MainActivity",
        "sync/DualVolumeSyncStoragePort.kt -> MainActivity",
        "sync/smb/SmbFileClient.kt -> MainActivity",
    ]), res_bad.violations[RULE_LAYERING]
    _report("sync → app_root", "sync 四个组件（五个文件）引用装配根逐条违例（含全限定名）；di / browser → app_root 合法")


def _t_git_monotonic_and_bad_ref(tmp: Path) -> None:
    def git(cwd: Path, *cmd: str) -> None:
        subprocess.run(["git", *cmd], cwd=str(cwd), capture_output=True, text=True, check=True)

    # 场景 A：提交前扩容 / 提交后扩容 / 坏 ref
    repo = tmp / "repo"
    _fixture(repo, {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n"
            "enum class MediaKind { VIDEO }\nfun k(i: BrowseItem) = i\n"),
        "data/model/BrowseItem.kt": "data class BrowseItem(val x: Int)\n",
    })
    baseline_file = repo / BASELINE_RELPATH
    baseline_file.parent.mkdir(parents=True, exist_ok=True)
    b1 = empty_baseline()
    b1[RULE_LAYERING] = ["domain/model/MediaKind.kt -> data.model.BrowseItem"]
    write_baseline(baseline_file, b1)
    git(repo, "init", "-q")
    git(repo, "config", "user.email", "test@example.com")
    git(repo, "config", "user.name", "Tester")
    git(repo, "add", ".")
    git(repo, "commit", "-q", "-m", "init baseline")

    assert run_check(repo, baseline_file, "auto", False, False) == 0
    assert run_check(repo, baseline_file, "nonexistent-ref", False, False) != 0, "不可读 ref 必须失败"

    _fixture(repo, {
        "data/model/FolderStats.kt": "data class FolderStats(val n: Int)\n",
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n"
            "import cn.vectory.syncplayer.data.model.FolderStats\n"
            "enum class MediaKind { VIDEO }\nfun k(i: BrowseItem, f: FolderStats) = i\n"),
    })
    b2 = empty_baseline()
    b2[RULE_LAYERING] = [
        "domain/model/MediaKind.kt -> data.model.BrowseItem",
        "domain/model/MediaKind.kt -> data.model.FolderStats",
    ]
    write_baseline(baseline_file, b2)
    assert run_check(repo, baseline_file, "auto", False, False) != 0, "提交前扩容必须失败"
    git(repo, "add", ".")
    git(repo, "commit", "-q", "-m", "grow baseline")
    assert run_check(repo, baseline_file, "auto", False, False) != 0, "提交后默认 auto 检查仍必须捕捉扩容"
    assert run_check(repo, baseline_file, "HEAD~1", False, False) != 0, "相对 HEAD~1 必须失败"

    # 场景 B：合并提交回退已清理的条目（绕过 TREESAME），即使传入早期 --baseline-ref 也必须失败
    repo_m = tmp / "repo_merge_rollback"
    _fixture(repo_m, {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n"
            "enum class MediaKind { VIDEO }\nfun k(i: BrowseItem) = i\n"),
        "data/model/BrowseItem.kt": "data class BrowseItem(val x: Int)\n",
    })
    bfm = repo_m / BASELINE_RELPATH
    bfm.parent.mkdir(parents=True, exist_ok=True)
    write_baseline(bfm, b1)
    git(repo_m, "init", "-b", "main", "-q")
    git(repo_m, "config", "user.email", "test@example.com")
    git(repo_m, "config", "user.name", "Tester")
    git(repo_m, "add", ".")
    git(repo_m, "commit", "-q", "-m", "base")
    git(repo_m, "tag", "reviewed")
    git(repo_m, "checkout", "-q", "-b", "old_branch")
    (repo_m / "README.txt").write_text("touch\n", encoding="utf-8")
    git(repo_m, "add", ".")
    git(repo_m, "commit", "-q", "-m", "unrelated on branch")
    git(repo_m, "checkout", "-q", "main")
    _fixture(repo_m, {"domain/model/MediaKind.kt": "enum class MediaKind { VIDEO }\n"})
    write_baseline(bfm, empty_baseline())
    git(repo_m, "add", ".")
    git(repo_m, "commit", "-q", "-m", "prune on main")
    subprocess.run(["git", "merge", "--no-ff", "--no-commit", "old_branch"], cwd=str(repo_m), capture_output=True)
    _fixture(repo_m, {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n"
            "enum class MediaKind { VIDEO }\nfun k(i: BrowseItem) = i\n"),
    })
    write_baseline(bfm, b1)
    git(repo_m, "add", ".")
    git(repo_m, "commit", "-q", "-m", "merge keeping old baseline")
    assert run_check(repo_m, bfm, "reviewed", False, False) != 0, "合并回退已清理条目必须失败"

    # 场景 C：支线删除白名单文件再原样重建并合入主线，合并后检查仍必须失败
    repo_d = tmp / "repo_branch_del_recreate"
    _fixture(repo_d, {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n"
            "enum class MediaKind { VIDEO }\nfun k(i: BrowseItem) = i\n"),
        "data/model/BrowseItem.kt": "data class BrowseItem(val x: Int)\n",
    })
    bfd = repo_d / BASELINE_RELPATH
    bfd.parent.mkdir(parents=True, exist_ok=True)
    write_baseline(bfd, b1)
    git(repo_d, "init", "-b", "main", "-q")
    git(repo_d, "config", "user.email", "test@example.com")
    git(repo_d, "config", "user.name", "Tester")
    git(repo_d, "add", ".")
    git(repo_d, "commit", "-q", "-m", "base")
    git(repo_d, "checkout", "-q", "-b", "sneaky")
    bfd.unlink()
    git(repo_d, "add", "-A")
    git(repo_d, "commit", "-q", "-m", "delete baseline on branch")
    write_baseline(bfd, b1)
    git(repo_d, "add", "-A")
    git(repo_d, "commit", "-q", "-m", "recreate same baseline on branch")
    git(repo_d, "checkout", "-q", "main")
    (repo_d / "README.txt").write_text("main edit\n", encoding="utf-8")
    git(repo_d, "add", ".")
    git(repo_d, "commit", "-q", "-m", "main progress")
    git(repo_d, "merge", "--no-ff", "-q", "-m", "merge sneaky", "sneaky")
    assert run_check(repo_d, bfd, "auto", False, False) != 0, "支线删除再重建合入主线必须失败"

    # 场景 D：合法并行分支各自 prune 不同旧债后合入主线（B(merge) = ∅ ⊆ A ∩ B）必须通过（防误报）
    repo_ok = tmp / "repo_parallel_prune_ok"
    _fixture(repo_ok, {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n"
            "import cn.vectory.syncplayer.data.model.FolderStats\n"
            "enum class MediaKind { VIDEO }\nfun k(i: BrowseItem, f: FolderStats) = i\n"),
        "data/model/BrowseItem.kt": "data class BrowseItem(val x: Int)\n",
        "data/model/FolderStats.kt": "data class FolderStats(val n: Int)\n",
    })
    bfo = repo_ok / BASELINE_RELPATH
    bfo.parent.mkdir(parents=True, exist_ok=True)
    write_baseline(bfo, b2)
    git(repo_ok, "init", "-b", "main", "-q")
    git(repo_ok, "config", "user.email", "test@example.com")
    git(repo_ok, "config", "user.name", "Tester")
    git(repo_ok, "add", ".")
    git(repo_ok, "commit", "-q", "-m", "base")
    git(repo_ok, "checkout", "-q", "-b", "branch_b")
    _fixture(repo_ok, {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.BrowseItem\n"
            "enum class MediaKind { VIDEO }\nfun k(i: BrowseItem) = i\n"),
    })
    write_baseline(bfo, b1)
    git(repo_ok, "add", ".")
    git(repo_ok, "commit", "-q", "-m", "prune FolderStats on branch_b")
    git(repo_ok, "checkout", "-q", "main")
    b_only_folder = empty_baseline()
    b_only_folder[RULE_LAYERING] = ["domain/model/MediaKind.kt -> data.model.FolderStats"]
    _fixture(repo_ok, {
        "domain/model/MediaKind.kt": (
            "import cn.vectory.syncplayer.data.model.FolderStats\n"
            "enum class MediaKind { VIDEO }\nfun k(f: FolderStats) = f\n"),
    })
    write_baseline(bfo, b_only_folder)
    git(repo_ok, "add", ".")
    git(repo_ok, "commit", "-q", "-m", "prune BrowseItem on main")
    subprocess.run(["git", "merge", "--no-ff", "--no-commit", "branch_b"], cwd=str(repo_ok), capture_output=True)
    _fixture(repo_ok, {"domain/model/MediaKind.kt": "enum class MediaKind { VIDEO }\n"})
    write_baseline(bfo, empty_baseline())
    git(repo_ok, "add", ".")
    git(repo_ok, "commit", "-q", "-m", "merge parallel prunes")
    assert run_check(repo_ok, bfo, "auto", False, False) == 0, "合法并行分支各自 prune 后合入必须通过"

    # 场景 E：浅克隆 (git clone --depth=1) 不得因看不到父提交而放行已提交的白名单扩容
    shallow_dst = tmp / "repo_shallow"
    subprocess.run(
        ["git", "clone", "-q", "--depth=1", "file://" + str(repo.resolve()), str(shallow_dst)],
        check=True, capture_output=True, text=True,
    )
    assert run_check(shallow_dst, shallow_dst / BASELINE_RELPATH, "auto", False, False) != 0, "浅克隆必须拒绝静默放行"

    _report("Git DAG 单调性与坏 ref", "提交扩容/合并回退/支线删重建合入/并行合法 prune 合并/浅克隆拦截/坏 ref 均验证通过")


def _report(name: str, detail: str) -> None:
    print("  ✓ %s — %s" % (name, detail))


def self_test() -> int:
    tests = [
        _t_new_violation,
        _t_equal_swap,
        _t_three_cycle,
        _t_growth_and_stale,
        _t_prune_passes,
        _t_parsing,
        _t_parsing_edge_cases,
        _t_playback_component,
        _t_sync_app_root,
        _t_git_monotonic_and_bad_ref,
    ]
    failed = 0
    with tempfile.TemporaryDirectory(prefix="arch_check_selftest_") as tmp:
        base = Path(tmp)
        for t in tests:
            try:
                t(base / t.__name__)
            except AssertionError as e:
                failed += 1
                print("  ✗ %s 失败: %s" % (t.__name__[3:], e))
            except Exception as e:  # noqa: BLE001 — 自测里任何异常都算失败
                failed += 1
                print("  ✗ %s 异常: %r" % (t.__name__[3:], e))
    print("self-test: %d/%d 通过" % (len(tests) - failed, len(tests)))
    return 1 if failed else 0


# ----------------------------------------------------------------------------
# 入口
# ----------------------------------------------------------------------------

def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="Sync Player 架构依赖方向检查器（只减不增白名单）")
    ap.add_argument("--self-test", action="store_true", help="运行夹具自测")
    ap.add_argument("--list", action="store_true", help="列出全部存量违例（标注 白名单/新增）")
    ap.add_argument("--verbose", action="store_true", help="默认输出外再列出全部白名单条目")
    ap.add_argument("--prune-baseline", action="store_true", help="删除已修复旧债的白名单条目（只减不增），然后重新检查")
    ap.add_argument("--write-baseline", action="store_true", help="用当前存量违例初始化白名单（文件已存在则拒绝）")
    ap.add_argument("--baseline-ref", default="auto", help="白名单扩容比对基准 git ref（默认 auto：校验 HEAD 与提交历史单调性；传具体 ref 则严格比对且不可读即失败）")
    ap.add_argument("--no-ref", action="store_true", help="跳过白名单扩容比对")
    ap.add_argument("--root", type=Path, default=None, help="仓库根目录（默认按脚本位置推导）")
    ap.add_argument("--baseline", type=Path, default=None, help="白名单路径（默认 scripts/arch_baseline.json）")
    ap.add_argument("--show-matrix", action="store_true", help="打印分层矩阵后退出")
    args = ap.parse_args(argv)

    if args.self_test:
        return self_test()
    root = (args.root or Path(__file__).resolve().parent.parent).resolve()
    baseline_path = args.baseline or root / BASELINE_RELPATH
    if args.show_matrix:
        for src, forbidden in _layer_description():
            print("%-40s 不得引用 → %s" % (src, forbidden))
        return 0
    if args.write_baseline:
        if baseline_path.exists():
            print("❌ 白名单已存在: %s（只减不增；拒绝覆盖）" % baseline_path)
            return 2
        res = scan_tree(root)
        write_baseline(baseline_path, res.violations)
        print("✅ 已写入白名单 %s（%d 条）" % (baseline_path, sum(len(v) for v in res.violations.values())))
        return 0
    if args.prune_baseline:
        baseline = load_baseline(baseline_path)
        actual = scan_tree(root).violations
        pruned = prune(baseline, actual)
        removed = _diff(baseline, actual)
        if removed:
            write_baseline(baseline_path, pruned)
            print("已删减 %d 条过时白名单：" % sum(len(v) for v in removed.values()))
            for rule, items in removed.items():
                for e in items:
                    print("  - [%s] %s" % (rule, e))
        else:
            print("白名单无过时条目，无需删减。")
    return run_check(root, baseline_path, None if args.no_ref else args.baseline_ref, args.verbose, args.list)


if __name__ == "__main__":
    sys.exit(main())

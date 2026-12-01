package com.github.catvod.spider;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * fish jar 补丁：只做两件事，其余一切保持 fish 原生。
 *
 * 1) 旧磁力查盘：fish 原本按 task_id 走 get_task_status 查，task_id 丢了就查不到。
 *    本补丁在 fish 查盘之前，先按 btih 走 get_user_task 查（零配额只读），
 *    查到 file_id 就交给 fish 原有逻辑列目录铺线。
 *    线路名、铺开格式、封面全部由 fish 自己产出，本补丁不改任何命名。
 *
 * 2) m3u8 去广告：删掉与 m3u8 不同目录的分片段。
 */
public final class FishPushPatch {

    private FishPushPatch() {}

    // ---------- 旧磁力查盘 ----------

    /**
     * 按 btih 查 115 盘上是否已有该磁力（零配额只读），命中直接返回 fish 认的 JSONObject。
     *
     * fish 的 C0433l0.G(String) 返回 JSONObject，h1() 用 R() 把它转成文件数组。
     * 本方法构造同样的结构：{"files":[{...}, ...]}，字段对齐 115 文件列表。
     *
     * @param magnetOrHash 磁力链接或 info_hash
     * @return 命中返回 JSONObject；查不到返回 null（交 fish 原有 get_task_status 逻辑）
     */
    public static Object lookupJson(String magnetOrHash) {
        try {
            if (magnetOrHash == null || magnetOrHash.isEmpty()) return null;
            String ih = P115.btihOfPublic(magnetOrHash);
            if (ih == null || ih.isEmpty()) return null;

            List<String[]> vids = P115.listVideosReadOnly(magnetOrHash);
            if (vids == null || vids.isEmpty()) return null;

            // 构造 fish 认的结构：files 数组，每项 {n=文件名, fid=真 file_id}
            // fish 的 j1() 用 fid 拼集 id，playerContent 再用 g0(fid) 取直链。
            org.json.JSONArray files = new org.json.JSONArray();
            for (String[] v : vids) {
                if (v == null || v.length < 2) continue;
                String vid = (v.length > 2 && v[2] != null && !v[2].isEmpty()) ? v[2] : v[1];
                org.json.JSONObject f = new org.json.JSONObject();
                f.put("n", v[0]);        // 文件名
                f.put("fid", vid);       // 真 file_id（filterJunk 第 3 位）
                f.put("pc", v[1]);       // pickcode（兜底用）
                f.put("s", 0);
                files.put(f);
            }
            if (files.length() == 0) return null;

            org.json.JSONObject out = new org.json.JSONObject();
            out.put("files", files);
            out.put("state", true);
            out.put("count", files.length());
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------- m3u8 去广告 ----------

    /**
     * 清洗 m3u8 正文：删掉与 m3u8 不同目录的分片段。
     *
     * 判据只用「分片路径与 m3u8 同目录」——实测最干净：
     * 广告段来自异日期异路径，正片恒与 m3u8 同目录。
     * 不加关键词表、不加短时长规则（两者都实测误伤正片转场）。
     */
    public static String cleanM3u8(String base, String text) {
        try {
            if (base == null || text == null || text.isEmpty()) return text;
            if (!text.contains("#EXTINF")) return text;

            String dir = base.substring(0, base.lastIndexOf('/') + 1);
            String[] lines = text.replace("\r", "").split("\n");

            StringBuilder sb = new StringBuilder(text.length());
            String pendingExtinf = null;
            int kept = 0;

            for (String raw : lines) {
                String ln = raw.trim();
                if (ln.startsWith("#EXTINF")) {
                    pendingExtinf = raw;
                    continue;
                }
                if (ln.isEmpty()) continue;
                if (ln.startsWith("#")) {
                    if (pendingExtinf == null) sb.append(raw).append('\n');
                    continue;
                }
                String abs = ln.startsWith("http") ? ln : dir + ln;
                if (abs.startsWith(dir)) {
                    if (pendingExtinf != null) sb.append(pendingExtinf).append('\n');
                    sb.append(raw).append('\n');
                    kept++;
                }
                pendingExtinf = null;
            }

            String result = sb.toString();
            if (kept == 0 || !result.contains("#EXTINF")) return text;
            if (text.contains("#EXT-X-ENDLIST") && !result.contains("#EXT-X-ENDLIST")) {
                result = result + "#EXT-X-ENDLIST\n";
            }
            return result;
        } catch (Throwable t) {
            return text;
        }
    }

    /**
     * 接收 proxy://m3u8?u=<编码后的地址>，拉取并清洗后回吐。
     */
    public static Object[] proxy(java.util.Map<String, String> params) {
        try {
            if (params == null) return null;
            String u = params.get("u");
            if (u == null || u.isEmpty()) return null;
            String url = dec(u);
            if (url.isEmpty()) return null;

            String text = P115.httpText(url);
            if (text == null || text.isEmpty()) return null;

            String cleaned = cleanM3u8(url, text);
            return new Object[]{200, "application/vnd.apple.mpegurl", cleaned.getBytes("UTF-8")};
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 包装 playerContent 的返回 JSON：把 "url" 里的 m3u8 换成 localProxy。
     */
    public static String wrapJson(String json) {
        try {
            if (json == null || json.isEmpty()) return json;
            if (!json.contains(".m3u8")) return json;

            String key = "\"url\":\"";
            int i = json.indexOf(key);
            if (i < 0) return json;
            int start = i + key.length();
            int end = start;
            while (end < json.length()) {
                char c = json.charAt(end);
                if (c == '\\') { end += 2; continue; }
                if (c == '"') break;
                end++;
            }
            if (end >= json.length()) return json;

            String url = json.substring(start, end);
            if (!url.contains(".m3u8")) return json;
            if (url.startsWith("proxy://")) return json;

            String wrapped = "proxy://m3u8?u=" + URLEncoder.encode(url, "UTF-8");
            return json.substring(0, start) + wrapped + json.substring(end);
        } catch (Throwable t) {
            return json;
        }
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }
}

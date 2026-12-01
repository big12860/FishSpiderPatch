package com.github.catvod.spider;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * fish jar 补丁：只加去广告，其余一切保持 fish 原生。
 *
 * fish 原生已有（本补丁不碰）：
 *   - 磁力查盘铺开：h1() 会查 115/光鸭/迅雷盘上文件，铺「115原画 · N个文件」等线路
 *   - 线路命名、顺序、封面、网盘分享链、直播、字幕
 *
 * 唯一新增：m3u8 去广告（删掉与 m3u8 不同目录的分片段）。
 */
public final class FishPushPatch {

    private FishPushPatch() {}

    // ---------- 去广告 ----------

    /**
     * 清洗 m3u8 正文：删掉与 m3u8 不同目录的分片段。
     *
     * 判据只用「分片路径与 m3u8 同目录」——实测最干净：
     * 广告段来自异日期异路径，正片恒与 m3u8 同目录。
     * 不加关键词表、不加短时长规则（两者都实测误伤正片转场）。
     *
     * @param base m3u8 的 URL，用于取目录前缀
     * @param text m3u8 原文
     * @return 清洗后的文本；解析失败原样返回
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
                    // 其他标签原样保留（VERSION/TARGETDURATION/ENDLIST 等）
                    if (pendingExtinf == null) sb.append(raw).append('\n');
                    continue;
                }
                // 分片地址
                String abs = ln.startsWith("http") ? ln : dir + ln;
                if (abs.startsWith(dir)) {
                    if (pendingExtinf != null) sb.append(pendingExtinf).append('\n');
                    sb.append(raw).append('\n');
                    kept++;
                }
                pendingExtinf = null;
            }

            String result = sb.toString();
            // fail-open：没有保留任何分片，或语法不完整，原样返回
            if (kept == 0 || !result.contains("#EXTINF")) return text;
            if (text.contains("#EXT-X-ENDLIST") && !result.contains("#EXT-X-ENDLIST")) {
                result = result + "#EXT-X-ENDLIST\n";
            }
            return result;
        } catch (Throwable t) {
            return text;
        }
    }

    // ---------- localProxy 出口 ----------

    /**
     * 接收 proxy://m3u8?u=<编码后的地址>，拉取并清洗后回吐。
     *
     * @return Object[]{code, contentType, bytes}；非本补丁请求返回 null 交宿主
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

    // ---------- 工具 ----------

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    /** 把 m3u8 地址包成 localProxy 请求。 */
    public static String wrap(String url) {
        try {
            if (url == null || !url.contains(".m3u8")) return url;
            return "proxy://m3u8?u=" + URLEncoder.encode(url, "UTF-8");
        } catch (Exception e) {
            return url;
        }
    }

    /**
     * 包装 playerContent 的整个返回 JSON：把其中的 m3u8 播放地址换成 localProxy。
     *
     * 只动 "url" 字段里的 m3u8 值，其余字段原样保留。
     * 解析失败或没有 m3u8 时原样返回，绝不影响正常播放。
     */
    public static String wrapJson(String json) {
        try {
            if (json == null || json.isEmpty()) return json;
            if (!json.contains(".m3u8")) return json;

            // 找 "url":"xxx" 单链形态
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
            // 已经是 proxy 地址则不重复包装
            if (url.startsWith("proxy://")) return json;

            String wrapped = "proxy://m3u8?u=" + URLEncoder.encode(url, "UTF-8");
            return json.substring(0, start) + wrapped + json.substring(end);
        } catch (Throwable t) {
            return json;
        }
    }
}

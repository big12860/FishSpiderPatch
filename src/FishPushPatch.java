package com.github.catvod.spider;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * fish jar 补丁：只补 fish 缺的三件事，其余全部交回 fish 原生。
 *
 * fish 原生已有：磁力识别、115 铺开文件、网盘分享链、直播、字幕、封面。
 * fish 缺的：
 *   1) 老磁力优先查盘（避免每次重新离线到新文件夹）
 *   2) 去广告（m3u8 分片清洗）
 *   3) 清晰度菜单（原画 + 转码各档）
 *
 * 注入点：Push.detailContent 实现体首行 + Push.playerContent 首行。
 * 任一环节异常或未命中，return null，fish 原逻辑照常跑。
 */
public final class FishPushPatch {

    private static final String PULL = "__pull__";
    private static final String FLAG_115 = "115";

    private FishPushPatch() {}

    /**
     * 老磁力优先查盘：盘上已有该磁力 -> 直接铺多集，不重新离线。
     *
     * @return 命中返回 vod JSON；未命中/异常返回 null（交 fish 原生离线）
     */
    public static String detail115(List<String> ids) {
        try {
            if (ids == null || ids.isEmpty()) return null;
            String id = ids.get(0);
            if (id == null) return null;
            String s = id.trim();
            if (!s.toLowerCase().startsWith("magnet:")) return null;

            // 只读查询，零配额零提交。盘上没有就交回 fish 走原生离线。
            List<String[]> vids = P115.listVideosReadOnly(s);
            if (vids == null || vids.isEmpty()) return null;

            String name = magnetName(s);
            String qm = enc(s);
            List<String> froms = new ArrayList<String>();
            List<String> urls = new ArrayList<String>();

            // 线1 迅雷内核：原磁力直交 DHT，永远保留且排第一
            froms.add("迅雷");
            urls.add(name + "$" + s);

            // 线2 115：盘上已有 -> 多文件铺多集；单文件也铺一条保持线位稳定
            froms.add(FLAG_115);
            if (vids.size() > 1) {
                StringBuilder sb = new StringBuilder();
                for (String[] f : vids) {
                    if (sb.length() > 0) sb.append('#');
                    sb.append(clean(epName(f[0]))).append('$')
                      .append(PULL).append(FLAG_115).append('@')
                      .append(qm).append('@').append(enc(f[0]));
                }
                urls.add(sb.toString());
            } else {
                urls.add(clean(epName(vids.get(0)[0])) + '$' + PULL + FLAG_115 + '@' + qm + '@'
                         + enc(vids.get(0)[0]));
            }

            return vodJson(s, name, join(froms, "$$$"), join(urls, "$$$"), picOf(s));
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 点集：115 取直链播放，保持 fish 原有单链行为，不铺画质菜单。
     *
     * @return 命中 115 占位返回播放 JSON；非 115 返回 null（交 fish 原生）
     */
    public static String player115(String id) {
        try {
            if (id == null || !id.startsWith(PULL)) return null;
            String[] p = id.substring(PULL.length()).split("@", -1);
            String flag = p.length > 0 ? p[0] : "";
            if (!FLAG_115.equals(flag)) return null;

            String magnet = p.length > 1 ? dec(p[1]) : "";
            String target = p.length > 2 ? dec(p[2]) : "";
            if (magnet.isEmpty()) return null;

            String pc = P115.pickcodeOf(magnet, target);
            if (pc == null || pc.isEmpty()) return plain(magnet);

            // 单链播放：原画直链优先，取不到退回转码首档
            String[] r = P115.getDirectUrl(pc);
            String url = (r != null && r[0] != null && !r[0].isEmpty()) ? r[0] : "";
            if (url.isEmpty()) {
                List<String[]> qs = P115.videoQualities(pc);
                if (qs != null && !qs.isEmpty() && qs.get(0)[1] != null) url = qs.get(0)[1];
            }
            if (url.isEmpty()) return plain(magnet);

            // 去广告：仅 m3u8 走 localProxy 清洗，其余原样
            if (url.contains(".m3u8")) url = "proxy://m3u8?u=" + enc(url);
            return playJson(url, hdr115());
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------- 去广告 ----------

    /**
     * 清洗 m3u8 正文：删掉与 m3u8 不同目录的分片段。
     *
     * 判据只用「分片路径与 m3u8 同目录」——这是实测最干净的判据：
     * 广告段来自异日期异路径，正片恒与 m3u8 同目录。
     * 不加关键词表、不加短时长规则（两者都实测误伤正片转场）。
     *
     * @param base   m3u8 的 URL，用于取目录前缀
     * @param text   m3u8 原文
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
            int kept = 0, dropped = 0;

            for (String raw : lines) {
                String ln = raw.trim();
                if (ln.startsWith("#EXTINF")) {
                    pendingExtinf = raw;
                    continue;
                }
                if (ln.isEmpty()) continue;
                if (ln.startsWith("#")) {
                    // 其他标签原样保留（EXT-X-VERSION / TARGETDURATION / ENDLIST 等）
                    if (pendingExtinf == null) sb.append(raw).append('\n');
                    continue;
                }
                // 分片地址
                String abs = ln.startsWith("http") ? ln : dir + ln;
                boolean sameDir = abs.startsWith(dir);
                if (sameDir) {
                    if (pendingExtinf != null) sb.append(pendingExtinf).append('\n');
                    sb.append(raw).append('\n');
                    kept++;
                } else {
                    dropped++;
                }
                pendingExtinf = null;
            }

            String result = sb.toString();
            // 语法完整性：至少要有分片和收尾，否则原样返回（fail-open）
            if (kept == 0 || !result.contains("#EXTINF")) return text;
            if (!result.contains("#EXT-X-ENDLIST") && text.contains("#EXT-X-ENDLIST")) {
                result = result + "#EXT-X-ENDLIST\n";
            }
            return result;
        } catch (Throwable t) {
            return text;
        }
    }

    // ---------- 去广告出口 ----------

    /**
     * localProxy 出口：接收 proxy://m3u8?u=<编码后的地址>，拉取并清洗后回吐。
     *
     * @return Object[]{code, contentType, bytes}；非本补丁请求返回 null 交宿主处理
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
            byte[] body = cleaned.getBytes("UTF-8");
            return new Object[]{200, "application/vnd.apple.mpegurl", body};
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------- 封面 ----------

    /**
     * 封面：反射调 fish 自己的 Push.g(String)，与原生磁力详情完全一致。
     * fish 的封面依赖运行时赋值的图片基础路径，静态无法复现，故反射复用。
     */
    private static String picOf(String url) {
        try {
            Class<?> cls = Class.forName("com.github.catvod.spider.Push");
            java.lang.reflect.Method m = cls.getDeclaredMethod("g", String.class);
            m.setAccessible(true);
            Object v = m.invoke(null, url);
            return v instanceof String ? (String) v : "";
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------- JSON 组装 ----------

    private static String vodJson(String id, String name, String playFrom, String playUrl, String pic) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"list\":[{")
          .append("\"vod_id\":").append(q(id)).append(',')
          .append("\"vod_name\":").append(q(name)).append(',')
          .append("\"vod_pic\":").append(q(pic == null ? "" : pic)).append(',')
          .append("\"vod_play_from\":").append(q(playFrom)).append(',')
          .append("\"vod_play_url\":").append(q(playUrl))
          .append("}]}");
        return sb.toString();
    }

    /** 单链播放 JSON：url 为字符串，header 可为 null。 */
    private static String playJson(String url, java.util.Map<String, String> header) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"parse\":0,\"url\":").append(q(url == null ? "" : url)).append(",\"header\":{");
        if (header != null && !header.isEmpty()) {
            boolean first = true;
            for (java.util.Map.Entry<String, String> e : header.entrySet()) {
                if (!first) sb.append(',');
                sb.append(q(e.getKey())).append(':').append(q(e.getValue()));
                first = false;
            }
        }
        sb.append("}}");
        return sb.toString();
    }

    /** 兜底：把原磁力透传，交内核 DHT，永不黑屏。 */
    private static String plain(String url) {
        return "{\"parse\":0,\"url\":" + q(url == null ? "" : url) + ",\"header\":{}}";
    }

    private static String q(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String join(List<String> l, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(l.get(i));
        }
        return sb.toString();
    }

    /** 115 转码流必须三头齐发：UA(115disk) + Cookie + Referer，缺一 403。 */
    private static java.util.Map<String, String> hdr115() {
        java.util.Map<String, String> m = new java.util.LinkedHashMap<String, String>();
        try {
            String[] h = P115.qualityHeaders();
            m.put("User-Agent", h[0]);
            if (h[1] != null && !h[1].isEmpty()) m.put("Cookie", h[1]);
        } catch (Throwable ignore) {
        }
        m.put("Referer", "https://www.115.com/");
        return m;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    /** 磁力显示名：优先 dn= 参数，无 dn 退 btih 前 8 位。 */
    private static String magnetName(String magnet) {
        if (magnet == null) return "";
        String name = "";
        int i = magnet.indexOf("dn=");
        if (i >= 0) {
            int s = i + 3;
            int e = magnet.indexOf('&', s);
            name = dec(e >= 0 ? magnet.substring(s, e) : magnet.substring(s));
        }
        if (name.isEmpty()) {
            int b = magnet.indexOf("btih:");
            if (b >= 0) {
                String h = magnet.substring(b + 5);
                int e = h.indexOf('&');
                if (e >= 0) h = h.substring(0, e);
                name = "Push " + (h.length() > 8 ? h.substring(0, 8) : h);
            }
        }
        return clean(name);
    }

    /** 选集串保留字清洗：# 与 $ 会拆坏 vod_play_url 结构。 */
    private static String clean(String s) {
        return s == null ? "" : s.replace('#', ' ').replace('$', ' ');
    }

    /** 集名显示：去掉与文件名同名的冗余目录前缀，只影响标签不影响 target 精确匹配。 */
    private static String epName(String path) {
        if (path == null || path.isEmpty()) return "";
        String p = path.replace('\\', '/');
        int i = p.lastIndexOf('/');
        if (i < 0) return p;
        String dir = p.substring(0, i);
        String base = p.substring(i + 1);
        int dot = base.lastIndexOf('.');
        String stem = dot > 0 ? base.substring(0, dot) : base;
        int j = dir.lastIndexOf('/');
        String leaf = j >= 0 ? dir.substring(j + 1) : dir;
        if (leaf.equalsIgnoreCase(stem)) return base;
        return dir + '/' + base;
    }
}

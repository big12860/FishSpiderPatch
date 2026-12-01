package com.github.catvod.spider;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * fish jar 的 115 补丁（只做 115，PikPak 留待后续）。
 *
 * 注入点：Push.$host$6c1ebb3cb60973b4(List) 与 Push.playerContent 方法首。
 * 语义：命中盘上已有磁力 -> 直接铺多集线并返回；未命中/异常 -> 返回 null 回落 fish 原生。
 *
 * 零外部依赖：只用 JDK 标准库，不 import com.github.catvod.*，
 * 因此 CI 不需要 catvod-api.jar，也不会因 fish/宿主 API 变动而编译失败。
 *
 * 铁律：
 *  1) 老磁力查询零配额（get_user_task 单次只读），不提交、不删除、不改盘
 *  2) 任何异常都 return null，绝不影响 fish 原流程
 *  3) 点集出清晰度菜单：原画恒第一，其后转码各档（高→低）
 */
public final class FishPushPatch {

    private static final String PULL = "__pull__";
    private static final String FLAG_THUNDER = "迅雷";
    private static final String FLAG_115 = "115";

    private FishPushPatch() {}

    /**
     * 入口：仅处理磁力且 115 盘上已有该磁力的情形。
     *
     * @param ids detailContent 的入参
     * @return 命中时返回完整 Vod JSON 串；否则 null（由 fish 原生接管）
     */
    public static String detail115(List<String> ids) {
        try {
            if (ids == null || ids.isEmpty()) return null;
            String id = ids.get(0);
            if (id == null) return null;
            String s = id.trim();
            if (!s.toLowerCase().startsWith("magnet:")) return null;

            // 只读查询：盘上没有就交回 fish，让它走原生离线
            List<String[]> vids = P115.listVideosReadOnly(s);
            if (vids == null || vids.isEmpty()) return null;

            String name = magnetName(s);
            String qm = enc(s);
            List<String> froms = new ArrayList<String>();
            List<String> urls = new ArrayList<String>();

            // 线1 迅雷内核：原磁力直交 DHT，永远保留且排第一
            froms.add(FLAG_THUNDER);
            urls.add(name + "$" + s);

            // 线2 115：盘上已有 -> 多文件铺多集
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

            return vodJson(s, name, join(froms, "$$$"), join(urls, "$$$"));
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 点集：115 出清晰度菜单。
     *
     * @return 命中 115 占位时返回播放 JSON；非 115 返回 null（交 fish 原生）
     */
    public static String player115(String id) {
        try {
            if (id == null || !id.startsWith(PULL)) return null;
            String[] p = id.substring(PULL.length()).split("@", -1);
            String flag = p.length > 0 ? p[0] : "";
            if (!FLAG_115.equals(flag)) return null;

            String magnet = p.length > 1 ? dec(p[1]) : "";
            String target = p.length > 2 ? dec(p[2]) : "";

            String pc = P115.pickcodeOf(magnet, target);
            if (pc == null || pc.isEmpty()) return playJson(magnet, null);

            // 清晰度菜单：原画永远第一且不丢，其后转码各档（按高度降序）
            List<String> flat = new ArrayList<String>();
            String[] r = P115.getDirectUrl(pc);
            if (r != null && r[0] != null && !r[0].isEmpty()) {
                flat.add("原画");
                flat.add(r[0]);
            }
            List<String[]> qs = P115.videoQualities(pc);
            if (qs != null) {
                for (String[] q : qs) {
                    flat.add(q[0]);
                    flat.add(q[1]);
                }
            }
            if (flat.isEmpty()) return playJson(magnet, null);
            return playJson(flat, hdr115());
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------- JSON 组装（不依赖 org.json / catvod-api） ----------

    private static String vodJson(String id, String name, String playFrom, String playUrl) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"list\":[{")
          .append("\"vod_id\":").append(q(id)).append(',')
          .append("\"vod_name\":").append(q(name)).append(',')
          .append("\"vod_pic\":\"\"").append(',')
          .append("\"vod_play_from\":").append(q(playFrom)).append(',')
          .append("\"vod_play_url\":").append(q(playUrl))
          .append("}]}");
        return sb.toString();
    }

    /** url 可为 String（单链）或 List<String>（扁平画质菜单）；header 可为 null。 */
    private static String playJson(Object url, java.util.Map<String, String> header) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"parse\":0,\"url\":");
        if (url instanceof List) {
            List<?> l = (List<?>) url;
            sb.append('[');
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(q(String.valueOf(l.get(i))));
            }
            sb.append(']');
        } else {
            sb.append(q(String.valueOf(url)));
        }
        sb.append(",\"header\":{");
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
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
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

package com.github.catvod.spider;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.List;

/**
 * fish jar 补丁：只做两件事。
 *
 * 1) 旧磁力查盘铺线：fish 按 task_id 查，task_id 丢了就查不到，会重新离线。
 *    本补丁先按 btih 走 get_user_task 查（零配额只读），命中就自己铺 115 一条线。
 *    只铺 115，不带迅雷/光鸭（用户那套工具离线的文件只在 115 盘上）。
 *    未命中或异常一律 return null，交回 fish 原生流程。
 *
 * 2) 广告文件处理：按 sha1 黑名单过滤选集（防播到广告）+ 删除盘上广告文件。
 */
public final class FishPushPatch {

    private static final String PULL = "__pull__";
    private static final String FLAG_115 = "115";
    /** fish 原生线路名格式：115原画 · N个文件 */
    private static final String LINE_115_FMT = "115原画 · %d个文件";

    private FishPushPatch() {}

    // ---------- 旧磁力查盘（自己铺线，只出 115 一条） ----------

    /**
     * 旧磁力查盘：盘上已有该磁力时，直接铺 115 一条线，不重新离线。
     *
     * 只出 115 一条线（不带迅雷/光鸭），因为用户那套工具离线的文件只在 115 盘上。
     * 集 id = __pull__115@quote(磁力)@quote(文件名)，由 player115 取直链。
     */
    public static String detail115(List<String> ids) {
        try {
            if (ids == null || ids.isEmpty()) return null;
            String id = ids.get(0);
            if (id == null) return null;
            String s = id.trim();
            boolean isEd2k = P115.isEd2k(s);
            if (!isEd2k && !s.toLowerCase().startsWith("magnet:")) return null;

            // ed2k: 一条链接只有一个文件, 天然单集, 不铺多集(对齐 py _v115_ls 直接 return [])
            if (isEd2k) return ed2kDetail(s);

            // 只读查询，零配额零提交。盘上没有就交回 fish 走原生离线。
            List<String[]> vids = P115.listVideosReadOnly(s);
            if (vids == null || vids.isEmpty()) return null;

            // 清广告文件：异步跑，不阻塞详情页（22 条 sha1 全库搜索很慢）
            P115.purgeAsync();

            String name = magnetName(s);
            String qm = enc(s);

            // 只铺 115 一条线。集 id 里直接带 pickcode，点集时无需再查盘（省一次全库查询）
            StringBuilder sb = new StringBuilder();
            for (String[] f : vids) {
                if (f == null || f.length < 2) continue;
                if (sb.length() > 0) sb.append('#');
                String pc = (f.length > 1 && f[1] != null) ? f[1] : "";
                sb.append(clean(epName(f[0]))).append('$')
                  .append(PULL).append(FLAG_115).append('@')
                  .append(qm).append('@').append(enc(f[0]))
                  .append('@').append(enc(pc));
            }
            if (sb.length() == 0) return null;

            String lineName = String.format(LINE_115_FMT, vids.size());
            return vodJson(s, name, lineName, sb.toString(), picOf(s));
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * ed2k 详情页铺线：一条链接一个文件，铺单集 115 线。
     *
     * 跟磁力一样：详情页只查不提交（零配额），查不到就 return null 交回 fish 原生。
     * 集 id 沿用 __pull__115@quote(链接)@quote(文件名)@空pickcode，
     * 点集时 player115 走 offlineEd2k 提交+定位。
     */
    private static String ed2kDetail(String s) {
        String[] meta = P115.ed2kMeta(s);
        if (meta == null) return null;
        String fname = meta[0];
        if (fname == null || fname.isEmpty()) return null;

        // 只读查盘：已离线就直接铺线，未离线交回 fish 原生（不在这里提交）
        if (!P115.ed2kOnDisk(meta[2])) return null;

        String qm = enc(s);
        StringBuilder sb = new StringBuilder();
        sb.append(clean(epName(fname))).append('$')
          .append(PULL).append(FLAG_115).append('@')
          .append(qm).append('@').append(enc(fname))
          .append('@');   // pickcode 留空, 点集时 offlineEd2k 现查
        String lineName = String.format(LINE_115_FMT, 1);
        return vodJson(s, clean(fname), lineName, sb.toString(), picOf(s));
    }

    /**
     * 点集：115 取直链单链播放（保持 fish 原有单链行为，不铺画质菜单）。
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

            // ed2k: 走独立入口（自带文件名/体积，定位逻辑与磁力不同）
            if (P115.isEd2k(magnet)) {
                String[] r = P115.offlineEd2kOne(magnet, 45000);
                String u = (r != null && r[0] != null && !r[0].isEmpty()) ? r[0] : "";
                if (u.isEmpty()) return plain(magnet);
                return playJson(u, hdr115());
            }

            // pickcode 已编进集 id（第 4 段），直接用；老格式没有才回退查盘
            String pc = p.length > 3 ? dec(p[3]) : "";
            if (pc.isEmpty()) pc = P115.pickcodeOf(magnet, target);
            if (pc == null || pc.isEmpty()) return plain(magnet);

            // 单链播放：原画直链优先，取不到退回转码首档
            String[] r = P115.getDirectUrl(pc);
            String url = (r != null && r[0] != null && !r[0].isEmpty()) ? r[0] : "";
            if (url.isEmpty()) {
                List<String[]> qs = P115.videoQualities(pc);
                if (qs != null && !qs.isEmpty() && qs.get(0)[1] != null) url = qs.get(0)[1];
            }
            if (url.isEmpty()) return plain(magnet);

            return playJson(url, hdr115());
        } catch (Throwable t) {
            return null;
        }
    }

    /** 封面：反射调 fish 自己的 Push.g(String)。 */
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

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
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

    /** 单链播放 JSON。 */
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

    /** 兜底：原磁力透传，交内核 DHT，永不黑屏。 */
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
}

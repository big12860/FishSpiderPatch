package com.github.catvod.spider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 115 网盘 SDK（纯 Java 移植自 Operit/py/p115.py 的 RSA 通道）。
 * 加密：PKCS1v1.5 + 115 专属 1024 位公钥 + 自定义 XOR 前缀，无 AES/ECDH/LZ4 依赖。
 * 凭证：/storage/emulated/0/tmp/auth/115_login.json {cookie,uid,app}
 */
public final class P115 {

    private static final String LOGIN_JSON = "/storage/emulated/0/tmp/auth/115_login.json";
    private static final String OFFLINE_API = "https://clouddownload.115.com/lixianssp/";
    private static final String DOWNURL_API = "https://proapi.115.com/app/chrome/downurl";
    private static final String FILES_API = "https://webapi.115.com/files";
    private static final String SEARCH_API = "https://webapi.115.com/files/search";
    private static final String VIDEO_API = "https://webapi.115.com/files/video";
    private static final String RB_DELETE_API = "https://webapi.115.com/rb/delete";
    private static final String JUNK_BL_PATH = "/storage/emulated/0/tmp/blacklist/junk_blacklist.json";
    private static final String UA = "Mozilla/5.0 115disk/36.2.28 115Browser/36.2.28 115wangpan_android/36.2.28";
    private static final String APP_VER = "36.2.28";
    private static final String[] VIDEO_EXT = {".mp4", ".mkv", ".avi", ".ts", ".mov", ".flv", ".wmv", ".rmvb", ".iso"};

    // 115 专属公钥 N / e
    private static final BigInteger N = new BigInteger(
            "8686980c0f5a24c4b9d43020cd2c22703ff3f450756529058b1cf88f09b8602136477198a6e2683149659bd122c33592fdb5ad47944ad1ea4d36c6b172aad6338c3bb6ac6227502d010993ac967d1aef00f0c8e038de2e4d3bc2ec368af2e9f10a6f1eda4f7262f136420c07c331b871bf139f74f3010e3c4fe57df3afb71683", 16);
    private static final BigInteger E = new BigInteger("10001", 16);
    private static final byte[] RSA_KEY = {(byte) 0x8d, (byte) 0xa5, (byte) 0xa5, (byte) 0x8d};
    private static final byte[] G_KEY_L = {0x78, 0x06, (byte) 0xad, 0x4c, 0x33, (byte) 0x86, 0x5d, 0x18, 0x4c, 0x01, 0x3f, 0x46};
    private static final byte[] G_KTS = {
            (byte)0xf0,(byte)0xe5,0x69,(byte)0xae,(byte)0xbf,(byte)0xdc,(byte)0xbf,(byte)0x8a,0x1a,0x45,(byte)0xe8,(byte)0xbe,0x7d,(byte)0xa6,0x73,(byte)0xb8,
            (byte)0xde,(byte)0x8f,(byte)0xe7,(byte)0xc4,0x45,(byte)0xda,(byte)0x86,(byte)0xc4,(byte)0x9b,0x64,(byte)0x8b,0x14,0x6a,(byte)0xb4,(byte)0xf1,(byte)0xaa,
            0x38,0x01,0x35,(byte)0x9e,0x26,0x69,0x2c,(byte)0x86,0x00,0x6b,0x4f,(byte)0xa5,0x36,0x34,0x62,(byte)0xa6,
            0x2a,(byte)0x96,0x68,0x18,(byte)0xf2,0x4a,(byte)0xfd,(byte)0xbd,0x6b,(byte)0x97,(byte)0x8f,0x4d,(byte)0x8f,(byte)0x89,0x13,(byte)0xb7,
            0x6c,(byte)0x8e,(byte)0x93,(byte)0xed,0x0e,0x0d,0x48,0x3e,(byte)0xd7,0x2f,(byte)0x88,(byte)0xd8,(byte)0xfe,(byte)0xfe,0x7e,(byte)0x86,
            0x50,(byte)0x95,0x4f,(byte)0xd1,(byte)0xeb,(byte)0x83,0x26,0x34,(byte)0xdb,0x66,0x7b,(byte)0x9c,0x7e,(byte)0x9d,0x7a,(byte)0x81,
            0x32,(byte)0xea,(byte)0xb6,0x33,(byte)0xde,0x3a,(byte)0xa9,0x59,0x34,0x66,0x3b,(byte)0xaa,(byte)0xba,(byte)0x81,0x60,0x48,
            (byte)0xb9,(byte)0xd5,(byte)0x81,(byte)0x9c,(byte)0xf8,0x6c,(byte)0x84,0x77,(byte)0xff,0x54,0x78,0x26,0x5f,(byte)0xbe,(byte)0xe8,0x1e,
            0x36,(byte)0x9f,0x34,(byte)0x80,0x5c,0x45,0x2c,(byte)0x9b,0x76,(byte)0xd5,0x1b,(byte)0x8f,(byte)0xcc,(byte)0xc3,(byte)0xb8,(byte)0xf5,
    };

    private P115() {}

    // ---------- 凭证 ----------
    private static String cookie = "";

    private static void loadCookie() {
        try {
            String s = readFile(LOGIN_JSON);
            if (s == null || s.isEmpty()) return;
            JSONObject d = new JSONObject(s);
            String c = d.optString("cookie", "");
            if (c.contains("UID=") && c.contains("CID=") && c.contains("SEID=")) cookie = c;
        } catch (Exception ignore) {
        }
    }

    private static String readFile(String path) {
        try {
            java.io.File f = new java.io.File(path);
            if (!f.exists()) return null;
            InputStream in = new java.io.FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- RSA 核心（逐字复刻 p115.py） ----------
    private static byte[] xor(byte[] src, byte[] key) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int len = key.length;
        int i = src.length & 0x03;
        if (i != 0) for (int j = 0; j < i; j++) out.write(src[j] ^ key[j]);
        int start = i;
        while (start < src.length) {
            int s = Math.min(start + len, src.length) - start;
            for (int j = 0; j < s; j++) out.write(src[start + j] ^ key[j]);
            start += len;
        }
        return out.toByteArray();
    }

    private static void reverse(byte[] a) {
        for (int i = 0, j = a.length - 1; i < j; i++, j--) {
            byte t = a[i]; a[i] = a[j]; a[j] = t;
        }
    }

    private static byte[] rsaGenKey(byte[] randKey, int skLen) {
        byte[] out = new byte[skLen];
        int length = skLen * (skLen - 1);
        int index = 0;
        for (int i = 0; i < skLen; i++) {
            int x = ((randKey[i] & 0xff) + (G_KTS[index] & 0xff)) & 0xff;
            out[i] = (byte) (G_KTS[length] ^ x);
            length -= skLen;
            index += skLen;
        }
        return out;
    }

    private static BigInteger padPkcs1(byte[] msg) {
        byte[] data = new byte[128];
        int padLen = 126 - msg.length;
        for (int i = 1; i <= padLen; i++) data[i] = 2;
        data[padLen + 1] = 0;
        System.arraycopy(msg, 0, data, padLen + 2, msg.length);
        return new BigInteger(1, data);
    }

    private static byte[] enc128(BigInteger v) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[128];
        if (b.length <= 128) System.arraycopy(b, 0, out, 128 - b.length, b.length);
        else System.arraycopy(b, b.length - 128, out, 0, 128);
        return out;
    }

    private static byte[] rsaEncWithPub(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int start = 0; start < data.length; start += 117) {
            int len = Math.min(117, data.length - start);
            byte[] chunk = Arrays.copyOfRange(data, start, start + len);
            byte[] c = enc128(padPkcs1(chunk).modPow(E, N));
            out.write(c, 0, 128);
        }
        return out.toByteArray();
    }

    private static byte[] rsaDecWithPub(byte[] cipher) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int start = 0; start < cipher.length; start += 128) {
            int len = Math.min(128, cipher.length - start);
            byte[] chunk = Arrays.copyOfRange(cipher, start, start + len);
            BigInteger p = new BigInteger(1, chunk).modPow(E, N);
            byte[] b = p.toByteArray();
            int idx = 0;
            while (idx < b.length - 1 && b[idx] == 0) idx++;
            int zero = -1;
            for (int i = idx; i < b.length; i++) if (b[i] == 0) { zero = i; break; }
            if (zero >= 0) out.write(b, zero + 1, b.length - zero - 1);
        }
        return out.toByteArray();
    }

    private static String rsaEncrypt(String plain) throws Exception {
        byte[] data = plain.getBytes(StandardCharsets.UTF_8);
        byte[] tmp = xor(data, RSA_KEY);
        reverse(tmp);
        byte[] xd = xor(tmp, G_KEY_L);
        byte[] xorData = new byte[16 + xd.length]; // 前 16 字节 RSA_RAND_KEY = 0x00
        System.arraycopy(xd, 0, xorData, 16, xd.length);
        return Base64.getEncoder().encodeToString(rsaEncWithPub(xorData));
    }

    private static String rsaDecrypt(String cipher) throws Exception {
        byte[] data = rsaDecWithPub(Base64.getDecoder().decode(cipher));
        byte[] randkey = Arrays.copyOfRange(data, 0, 16);
        byte[] keyL = rsaGenKey(randkey, 12);
        byte[] rest = Arrays.copyOfRange(data, 16, data.length);
        byte[] tmp = xor(rest, keyL);
        reverse(tmp);
        return new String(xor(tmp, RSA_KEY), StandardCharsets.UTF_8);
    }

    // ---------- HTTP ----------
    private static String http(String method, String url, String body, String contentType) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            if (!cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
                conn.setRequestProperty("Referer", "https://www.115.com/");
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", contentType);
                OutputStream os = conn.getOutputStream();
                os.write(body.getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.close();
            }
            InputStream in = conn.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 原样取文本(保留换行)，供 m3u8 等按行解析用；失败 null。 */
    public static String httpText(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            if (!cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
                conn.setRequestProperty("Referer", "https://www.115.com/");
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** RSA POST + 响应解密，返回解密后的内层 JSONObject（失败 null）。 */
    private static JSONObject apiPostRsa(String url, JSONObject payload, int timeout) {
        try {
            String enc = rsaEncrypt(payload.toString());
            String form = "data=" + URLEncoder.encode(enc, "UTF-8");
            String resp = http("POST", url, form, "application/x-www-form-urlencoded");
            if (resp == null) return null;
            JSONObject js = new JSONObject(resp);
            String data = js.optString("data", "");
            if (data.isEmpty()) return null;
            return new JSONObject(rsaDecrypt(data));
        } catch (Exception e) {
            return null;
        }
    }

    public static String btihOfPublic(String magnet) { return btihOf(magnet); }

    private static String btihOf(String magnet) {
        if (magnet == null) return null;
        Matcher m = Pattern.compile("btih:([0-9a-fA-F]{40})").matcher(magnet);
        return m.find() ? m.group(1).toLowerCase() : null;
    }

    // ---------- ed2k ----------
    // ed2k 标准形: ed2k://|file|<文件名>|<字节数>|<32位hash>|/
    // 尾部不锚定: 兼容 ed2k://|file|a.mkv|123|hash|/|sources,1.2.3.4:80|/ 这类带 sources 的变体,
    // 否则解析失败会回落 fish 原生 → 落播放器内核 → 盒子崩。
    // 库里存的文件名可能是 percent-encoded, 115 离线响应里是解码后的原文,
    // 故解析时统一 decode 后再用于搜索匹配 (对齐 py _ed2k_meta)。
    private static final Pattern ED2K_RE =
            Pattern.compile("^ed2k://\\|file\\|([^|]+)\\|(\\d+)\\|([0-9a-fA-F]{32})",
                    Pattern.CASE_INSENSITIVE);

    public static boolean isEd2k(String url) {
        return url != null && url.trim().toLowerCase().startsWith("ed2k://");
    }

    /** ed2k -> [文件名, 字节数(字符串), 小写hash]; 非 ed2k / 格式不标准返回 null。 */
    public static String[] ed2kMeta(String url) {
        if (url == null) return null;
        Matcher m = ED2K_RE.matcher(url.trim());
        if (!m.find()) return null;
        String raw = m.group(1);
        String name;
        try {
            name = java.net.URLDecoder.decode(raw, "UTF-8");
        } catch (Exception e) {
            name = raw;
        }
        // py: unquote 没变化 且 无 % 但含 + 时, 把 + 当空格
        if (name.equals(raw) && raw.indexOf('%') < 0 && raw.indexOf('+') >= 0) {
            name = raw.replace('+', ' ');
        }
        return new String[]{name, m.group(2), m.group(3).toLowerCase()};
    }

    /** 磁力/ed2k 统一取 hash(小写); 抽不到返回 null。 */
    public static String hashOf(String url) {
        String ih = btihOf(url);
        if (ih != null) return ih;
        String[] m = ed2kMeta(url);
        return m == null ? null : m[2];
    }

    // ---------- push 前缀剥离 ----------
    // 盒子（TVBox 壳）push 裸磁力 / ed2k 会崩（没有 DHT/ed2k 内核，内核一接手就崩）。
    // 绕过办法：push 时在前面套一个网盘分享链前缀，形如
    //     https://115.com/s/magnet:?xt=urn:btih:....
    //     https://115.com/s/ed2k://|file|xxx.mkv|123456|0123456789abcdef0123456789abcdef|/
    // 壳看到 115.com/s/ 就当成网盘分享链推，不落内核；fish 接到后由本补丁把真链接剥出来走 115 离线。

    /** 从套壳链接里剥出真正的 magnet:/ed2k: 部分。
     *  - 裸 magnet:/ed2k:// → 原样返回（盒子直接推裸链接也照样走离线，绝不落内核）
     *  - 115.com/s/magnet:... → 剥出 magnet:... 部分
     *  - 真网盘分享链（不含磁力/ed2k）→ 返回 null，交 fish 原生转存流程
     */
    public static String unwrapPush(String s) {
        if (s == null) return null;
        String t = s.trim();

        // 0) 先解 fish/javranking 的 base64 壳：c() 认 push@<base64>，javranking 认 b64:<base64>
        //    补丁在 c() 之前拿到原始 id，必须自己解，否则 b64/push@ 形态剥不出 magnet/ed2k → 回落原生。
        String low0 = t.toLowerCase();
        if (low0.startsWith("push@") || low0.startsWith("b64:")) {
            String payload = t.substring(t.indexOf('@') >= 0 && low0.startsWith("push@") ? 5 : 4);
            try {
                // urlsafe base64（javranking _b64u_enc）与标准 base64（fish c()）都试
                String pad = payload + "==".substring(0, (4 - payload.length() % 4) % 4);
                byte[] raw;
                try {
                    raw = java.util.Base64.getUrlDecoder().decode(pad);
                } catch (Exception e1) {
                    raw = java.util.Base64.getDecoder().decode(pad);
                }
                String dec = new String(raw, "UTF-8").trim();
                String dlow = dec.toLowerCase();
                if (dlow.startsWith("magnet:") || dlow.startsWith("ed2k://")) return dec;
                String r = extractLink(dec);
                if (r != null) return r;
            } catch (Exception ignore) {
            }
        }

        String low = t.toLowerCase();
        if (low.startsWith("magnet:") || low.startsWith("ed2k://")) return t;
        String real = extractLink(t);
        if (real != null) return real;
        try {
            String dec = java.net.URLDecoder.decode(t, "UTF-8");
            if (!dec.equals(t)) {
                String d = dec.trim();
                String dlow = d.toLowerCase();
                if (dlow.startsWith("magnet:") || dlow.startsWith("ed2k://")) return d;
                return extractLink(d);
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    /** 在字符串里定位第一个 magnet:/ed2k:// 并截到末尾；本身已是裸链接返回 null。 */
    private static String extractLink(String t) {
        if (t == null) return null;
        String low = t.toLowerCase();
        if (low.startsWith("magnet:") || low.startsWith("ed2k://")) return null;
        int mi = low.indexOf("magnet:");
        int ei = low.indexOf("ed2k://");
        int i;
        if (mi >= 0 && ei >= 0) i = Math.min(mi, ei);
        else if (mi >= 0) i = mi;
        else if (ei >= 0) i = ei;
        else return null;
        String real = t.substring(i).trim();
        return real.isEmpty() ? null : real;
    }

    // ---------- 离线 ----------
    public static String queryFileIdPublic(String infoHash) { return queryFileId(infoHash); }

    private static String queryFileId(String infoHash) {
        if (infoHash == null) return null;
        try {
            JSONObject p = new JSONObject();
            p.put("ac", "get_user_task");
            p.put("info_hash", infoHash);
            p.put("app", "android");
            p.put("app_ver", APP_VER);
            // py 版实测 0.1~0.6s；超时降到 3s，避免 115 慢时详情页卡 10s
            JSONObject inner = apiPostRsa(OFFLINE_API, p, 3000);
            if (inner == null) return null;
            String fid = inner.optString("file_id", "").trim();
            return fid.isEmpty() ? null : fid;
        } catch (Exception e) {
            return null;
        }
    }

    private static String waitFileId(String infoHash, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            String fid = queryFileId(infoHash);
            if (fid != null) return fid;
            sleep(1500);
        }
        return null;
    }

    /** 提交离线(磁力 / ed2k 同一条 add_task_url 通道, py 已实测 ed2k state:true)。 */
    private static JSONObject submitUrl(String url) {
        try {
            JSONObject p = new JSONObject();
            p.put("ac", "add_task_url");
            p.put("url", url);
            p.put("savepath_id", "0");
            p.put("app", "android");
            p.put("app_ver", APP_VER);
            return apiPostRsa(OFFLINE_API, p, 12000);
        } catch (Exception e) {
            return null;
        }
    }

    /** 列目录内视频，返回 [name, pickcode, sha1] 三元组。 */
    private static List<String[]> fetchFolderVideos(String fid) {
        List<String[]> out = new ArrayList<>();
        if (fid == null || fid.isEmpty()) return out;
        try {
            String url = FILES_API + "?cid=" + URLEncoder.encode(fid, "UTF-8") + "&limit=1000&offset=0&show_dir=1";
            String resp = http("GET", url, null, null);
            if (resp == null) return out;
            JSONObject js = new JSONObject(resp);
            Object dataO = js.opt("data");
            JSONArray arr;
            if (dataO instanceof JSONArray) arr = (JSONArray) dataO;
            else if (dataO instanceof JSONObject) arr = ((JSONObject) dataO).optJSONArray("list");
            else arr = js.optJSONArray("list");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.getJSONObject(i);
                String pc = it.optString("pc", it.optString("pickcode", ""));
                String nm = it.optString("n", it.optString("name", ""));
                String sha = it.optString("sha", it.optString("sha1", ""));
                if (pc.isEmpty() || !isVideo(nm)) continue;
                out.add(new String[]{nm, pc, sha});
            }
        } catch (Exception ignore) {
        }
        return out;
    }

    /** 递归列举目录内视频(两层深), 返回 [相对显示路径(含子目录), pickcode, sha1]。
     *  对齐 py _list_videos_recursive: 目录条目(fc==0 或无 pc 但有 fid)递归下钻,
     *  视频拼 prefix 路径; 单层磁力 prefix 为空, 嵌套磁力显示 '子目录/第01集.mp4'。 */
    private static List<String[]> fetchFolderVideosRecursive(String fid, String prefix, int depth) {
        List<String[]> out = new ArrayList<>();
        if (fid == null || fid.isEmpty() || depth > 2) return out;
        try {
            String url = FILES_API + "?cid=" + URLEncoder.encode(fid, "UTF-8") + "&limit=1000&offset=0&show_dir=1";
            String resp = http("GET", url, null, null);
            if (resp == null) return out;
            JSONObject js = new JSONObject(resp);
            Object dataO = js.opt("data");
            JSONArray arr;
            if (dataO instanceof JSONArray) arr = (JSONArray) dataO;
            else if (dataO instanceof JSONObject) arr = ((JSONObject) dataO).optJSONArray("list");
            else arr = js.optJSONArray("list");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.getJSONObject(i);
                String nm = it.optString("n", it.optString("name", ""));
                if (nm.isEmpty()) continue;
                String pc = it.optString("pc", it.optString("pickcode", ""));
                String subFid = it.optString("fid", it.optString("cid", ""));
                // 目录: fc==0 或无 pc 但有 fid -> 用 fid 作 cid 递归下钻
                if (it.optInt("fc", -1) == 0 || (pc.isEmpty() && !subFid.isEmpty())) {
                    out.addAll(fetchFolderVideosRecursive(subFid, prefix + nm + "/", depth + 1));
                    continue;
                }
                if (pc.isEmpty() || !isVideo(nm)) continue;
                String sha = it.optString("sha", it.optString("sha1", ""));

                // 第四位是真 file_id：fish 的 g0(fid) 取直链用它，pickcode 只作兜底
                String vid = subFid.isEmpty() ? pc : subFid;
                out.add(new String[]{prefix + nm, pc, sha, vid});
            }
        } catch (Exception ignore) {
        }
        return out;
    }

    // ---------- 广告文件清理（按 sha1 黑名单删除盘上文件，移植自 p115.py _purge_by_sha1） ----------

    /**
     * 按 sha1s 黑名单清理盘上广告文件。
     *
     * 逻辑（对齐 py 版）：
     *   1. 读 /storage/emulated/0/tmp/blacklist/junk_blacklist.json 的 sha1s
     *   2. 每个 sha1 作搜索词调 SEARCH_API 搜全盘（改名/换目录都能命中）
     *   3. 只取 sha 精确匹配的条目，收集 fid
     *   4. 批量 POST /rb/delete 删除（每批 100，aid=1 必带，否则隐藏文件静默失败）
     *
     * @return 删除成功的文件数；黑名单为空或异常返回 0
     */
    /** 异步清理广告文件：起 daemon 线程跑 purgeBySha1，不阻塞调用方。
     *  用 AtomicBoolean 防重入——同一时刻只允许一个清理任务在跑。 */
    private static final java.util.concurrent.atomic.AtomicBoolean PURGING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public static void purgeAsync() {
        if (!PURGING.compareAndSet(false, true)) return;   // 已有任务在跑，直接返回
        try {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try {
                        purgeBySha1();
                    } catch (Throwable ignore) {
                    } finally {
                        PURGING.set(false);
                    }
                }
            }, "P115-Purge");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            PURGING.set(false);
        }
    }

    public static int purgeBySha1() {
        try {
            List<String> sha1s = loadBlacklistSha1();
            if (sha1s.isEmpty()) return 0;
            int nDel = 0;
            for (String sha : sha1s) {
                try {
                    String url = SEARCH_API + "?search_value=" + URLEncoder.encode(sha, "UTF-8")
                               + "&limit=200&offset=0";
                    String resp = http("GET", url, null, null);
                    if (resp == null) continue;
                    JSONObject js = new JSONObject(resp);
                    Object d = js.opt("data");
                    JSONArray arr;
                    if (d instanceof JSONArray) arr = (JSONArray) d;
                    else if (d instanceof JSONObject) arr = ((JSONObject) d).optJSONArray("list");
                    else arr = js.optJSONArray("list");
                    if (arr == null) continue;

                    List<String> fids = new ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject it = arr.optJSONObject(i);
                        if (it == null) continue;
                        String fid = it.optString("fid", "");
                        String shaIn = it.optString("sha", it.optString("sha1", "")).toUpperCase();
                        if (!fid.isEmpty() && shaIn.equals(sha)) fids.add(fid);
                    }
                    // 每批 100 删
                    for (int i = 0; i < fids.size(); i += 100) {
                        int end = Math.min(i + 100, fids.size());
                        StringBuilder body = new StringBuilder();
                        for (int j = i; j < end; j++) {
                            if (body.length() > 0) body.append('&');
                            body.append("fid[").append(j - i).append("]=")
                                .append(URLEncoder.encode(fids.get(j), "UTF-8"));
                        }
                        // aid=1 必带：否则命中目录含隐藏文件时静默 errno=800007
                        body.append("&aid=1&ignore_warn=1");
                        String r2 = http("POST", RB_DELETE_API, body.toString(),
                                         "application/x-www-form-urlencoded");
                        if (r2 != null && r2.contains("\"state\":true")) nDel += (end - i);
                    }
                } catch (Exception ignore) {
                }
            }
            return nDel;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 读黑名单 json 的 sha1s，大写去重。文件缺失返回空表。 */
    private static List<String> loadBlacklistSha1() {
        List<String> out = new ArrayList<>();
        try {
            String s = readFile(JUNK_BL_PATH);
            if (s == null || s.isEmpty()) return out;
            JSONObject js = new JSONObject(s);
            JSONArray arr = js.optJSONArray("sha1s");
            if (arr == null) return out;
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                String v = arr.optString(i, "").trim().toUpperCase();
                if (!v.isEmpty() && seen.add(v)) out.add(v);
            }
        } catch (Throwable ignore) {
        }
        return out;
    }

    private static List<String[]> searchVideos(String kw) {
        List<String[]> out = new ArrayList<>();
        if (kw == null || kw.isEmpty()) return out;
        try {
            String url = SEARCH_API + "?keyword=" + URLEncoder.encode(kw, "UTF-8") + "&limit=50";
            String resp = http("GET", url, null, null);
            if (resp == null) return out;
            JSONObject js = new JSONObject(resp);
            Object d = js.opt("data");
            JSONArray arr = (d instanceof JSONArray) ? (JSONArray) d : js.optJSONArray("list");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.getJSONObject(i);
                String pc = it.optString("pc", it.optString("pickcode", ""));
                String nm = it.optString("n", it.optString("name", ""));
                if (pc.isEmpty() || !isVideo(nm)) continue;
                out.add(new String[]{nm, pc});
            }
        } catch (Exception ignore) {
        }
        return out;
    }

    private static boolean isVideo(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        for (String e : VIDEO_EXT) if (n.endsWith(e)) return true;
        return false;
    }

    private static List<String[]> dedup(List<String[]> files) {
        List<String[]> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String[] f : files) if (seen.add(f[1])) out.add(f);
        return out;
    }

    /**
     * 磁力离线并列出所有视频，返回 [集名, pickcode] 列表；失败返回空列表。
     * 路径：查旧任务 file_id（零配额）→ 提交离线 → 轮询专属目录 → 搜索兜底。
     */
    public static List<String[]> offlineAll(String magnet) {
        List<String[]> empty = new ArrayList<>();
        if (cookie.isEmpty()) loadCookie();
        if (cookie.isEmpty()) return empty;
        String ih = btihOf(magnet);
        if (ih == null) return empty;
        // 1) 旧磁力：已在网盘
        String fid = queryFileId(ih);
        if (fid != null) {
            List<String[]> vids = fetchFolderVideosRecursive(fid, "", 0);
            if (!vids.isEmpty()) return filterJunk(vids);
        }
        // 2) 新磁力：提交并轮询专属目录
        submitUrl(magnet);
        fid = waitFileId(ih, 60000);
        if (fid != null) {
            long end = System.currentTimeMillis() + 15000;
            while (System.currentTimeMillis() < end) {
                List<String[]> vids = fetchFolderVideosRecursive(fid, "", 0);
                if (!vids.isEmpty()) return filterJunk(vids);
                sleep(2000);
            }
        }
        // 3) 兜底：全库模糊搜索
        return dedup(searchVideos(ih));
    }

    /** 详情页铺线用：查盘 → 未命中就提交离线 → 短等专属目录列视频。
     *
     *  与 listVideosReadOnly 的区别：那个只查不提交，查不到返回空（会让详情页回落原生，
     *  盒子落到播放器内核就崩）。这里必须提交，保证「磁力永远走 115 离线」。
     *  waitMs 控制详情页最多等多久拿目录，避免界面卡死。
     */
    public static List<String[]> offlineList(String magnet, long waitMs) {
        List<String[]> empty = new ArrayList<>();
        if (cookie.isEmpty()) loadCookie();
        if (cookie.isEmpty()) return empty;
        String ih = btihOf(magnet);
        if (ih == null) return empty;
        String fid = queryFileId(ih);
        if (fid == null) {
            submitUrl(magnet);
            fid = waitFileId(ih, Math.max(0, waitMs));
        }
        if (fid == null) return empty;
        long end = System.currentTimeMillis() + 8000;
        while (true) {
            List<String[]> vids = fetchFolderVideosRecursive(fid, "", 0);
            if (!vids.isEmpty()) {
                List<String[]> out = filterJunk(vids);
                naturalSort(out);
                if (!out.isEmpty()) return out;
                return vids;
            }
            if (System.currentTimeMillis() >= end) return empty;
            sleep(2000);
        }
    }

    /** 铺线只读列举已离线目录的视频(不提交不离线, 零配额); 返回 [name, pickcode]。 */
    public static List<String[]> listVideosReadOnly(String magnet) {
        List<String[]> empty = new ArrayList<>();
        if (cookie.isEmpty()) loadCookie();
        if (cookie.isEmpty()) return empty;
        String ih = btihOf(magnet);
        if (ih == null) return empty;
        String fid = queryFileId(ih);
        if (fid == null) return empty;
        List<String[]> vids = filterJunk(fetchFolderVideosRecursive(fid, "", 0)); // 递归列举(支持嵌套子目录)
        naturalSort(vids); // 选集按文件名自然数序(第2集排第10集前); 115 API 返回顺序不可靠
        return vids;
    }

    /** 文件名自然排序: 数字段按数值, 非数字段按字典(大小写不敏感)。 */
    private static void naturalSort(List<String[]> vids) {
        java.util.Collections.sort(vids, new java.util.Comparator<String[]>() {
            public int compare(String[] a, String[] b) { return naturalCompare(a[0], b[0]); }
        });
    }

    private static int naturalCompare(String a, String b) {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i), cb = b.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int ia = i, ib = j;
                while (ia < a.length() && Character.isDigit(a.charAt(ia))) ia++;
                while (ib < b.length() && Character.isDigit(b.charAt(ib))) ib++;
                String ta = a.substring(i, ia).replaceFirst("^0+", "");
                String tb = b.substring(j, ib).replaceFirst("^0+", "");
                if (ta.isEmpty()) ta = "0";
                if (tb.isEmpty()) tb = "0";
                if (ta.length() != tb.length()) return ta.length() - tb.length();
                int c = ta.compareTo(tb);
                if (c != 0) return c;
                i = ia; j = ib;
            } else {
                if (ca != cb) return Character.compare(Character.toLowerCase(ca), Character.toLowerCase(cb));
                i++; j++;
            }
        }
        return (a.length() - i) - (b.length() - j);
    }

    /** 点集播放: 离线并按 targetName 精确取一个文件 -> 直链; 返回 [url, UA], 失败 url 空。 */
    public static String[] offlineOne(String magnet, String targetName) {
        String[] fail = {"", UA};
        List<String[]> all = offlineAll(magnet);
        if (all.isEmpty()) return fail;
        String pc = null;
        if (targetName != null && !targetName.isEmpty()) {
            String base = targetName.substring(targetName.lastIndexOf('/') + 1);
            for (String[] f : all) {
                if (f[0].equals(targetName) || f[0].equals(base) || f[0].endsWith("/" + base)) {
                    pc = f[1];
                    break;
                }
            }
        }
        if (pc == null) pc = all.get(0)[1]; // 没命中取第一个(单文件磁力保底)
        return getDirectUrl(pc);
    }

    // ---------- ed2k 离线（对齐 py offline_ed2k / _find_ed2k_pickcode） ----------

    /** 按 ed2k/磁力 hash 查离线任务(只读, 零配额)。返回任务 JSONObject 或 null。
     *  py 实测: hash 不存在返回 {'state':False,'errcode':10021}；命中返回该任务自己的
     *  info_hash/name/size/file_id/percentDone —— 严格按 hash 过滤, 不会串到别的任务。 */
    private static JSONObject queryTask(String ehash) {
        if (ehash == null || ehash.isEmpty()) return null;
        try {
            JSONObject p = new JSONObject();
            p.put("ac", "get_user_task");
            p.put("info_hash", ehash);
            p.put("app", "android");
            p.put("app_ver", APP_VER);
            JSONObject d = apiPostRsa(OFFLINE_API, p, 10000);
            if (d == null || !d.optBoolean("state", false)) return null;
            return d;
        } catch (Exception e) {
            return null;
        }
    }

    /** 离线任务是否已落盘: display_status=finished 或 status=1 且 percentDone>=100。 */
    private static boolean taskFinished(JSONObject task) {
        if (task == null) return false;
        if ("finished".equalsIgnoreCase(task.optString("display_status", ""))) return true;
        try {
            return task.optInt("status", 0) == 1 && task.optInt("percentDone", 0) >= 100;
        } catch (Exception e) {
            return false;
        }
    }

    /** 在网盘里按 (文件名, 字节数) 定位 ed2k 落盘文件, 返回 pickcode 或 null。
     *
     *  为什么不用目录接口: 离线落盘的目录 cid 走 files?cid= 在本网络被 405 拦(实测),
     *  而 files/search 正常。ed2k 一条链接只有一个文件, 文件名+体积双条件足够唯一,
     *  体积优先比对, 可挡住同名不同版本; 拿不到体积才退回文件名精确匹配。
     */
    private static String findEd2kPickcode(String fname, long fsize, long timeoutMs) {
        if (fname == null || fname.isEmpty()) return null;
        String base = fname.substring(fname.lastIndexOf('/') + 1).trim();
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        while (true) {
            List<String[]> cands = searchByName(base);
            if (!cands.isEmpty()) {
                // 1) 体积精确命中(最可靠: 同名不同码率/不同版本体积必不同)
                if (fsize > 0) {
                    for (String[] c : cands) {
                        if (Long.parseLong(c[2]) == fsize) return c[1];
                    }
                }
                // 2) 文件名精确命中(含路径的只比末段)
                String low = base.toLowerCase();
                for (String[] c : cands) {
                    String nm = c[0];
                    String tail = nm.substring(nm.lastIndexOf('/') + 1).toLowerCase();
                    if (tail.equals(low)) return c[1];
                }
                // 3) 体积未知时: 仅一个候选才敢用, 多个候选宁可等下一轮
                if (fsize <= 0 && cands.size() == 1) return cands.get(0)[1];
            }
            if (System.currentTimeMillis() >= deadline) return null;
            sleep(3000);
        }
    }

    /** files/search 按名搜视频, 返回 [文件名, pickcode, 体积字符串]。 */
    private static List<String[]> searchByName(String kw) {
        List<String[]> out = new ArrayList<>();
        if (kw == null || kw.isEmpty()) return out;
        try {
            String url = SEARCH_API + "?search_value=" + URLEncoder.encode(kw, "UTF-8")
                       + "&limit=100&offset=0";
            String resp = http("GET", url, null, null);
            if (resp == null) return out;
            JSONObject js = new JSONObject(resp);
            Object d = js.opt("data");
            JSONArray arr;
            if (d instanceof JSONArray) arr = (JSONArray) d;
            else if (d instanceof JSONObject) arr = ((JSONObject) d).optJSONArray("list");
            else arr = js.optJSONArray("list");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String pc = it.optString("pc", it.optString("pickcode", ""));
                if (pc.isEmpty()) continue;
                String nm = it.optString("n", it.optString("name", ""));
                if (!isVideo(nm)) continue;
                String sz = it.optString("s", it.optString("size", "0"));
                out.add(new String[]{nm, pc, sz.isEmpty() ? "0" : sz});
            }
        } catch (Exception ignore) {
        }
        return out;
    }

    /** 提交 ed2k 离线并返回视频 pickcode; 未完成/失败返回 null(调用方兜底裸 ed2k)。
     *
     *  115 的 add_task_url 对 ed2k 与磁力走同一条通道, py 实测 state:true 正常建任务;
     *  已存在的任务返回 errcode 10008(重复链接)但任务仍在, 直接进查询分支即可。
     */
    public static String offlineEd2k(String url, long timeoutMs) {
        if (cookie.isEmpty()) loadCookie();
        if (cookie.isEmpty()) return null;
        if (!isEd2k(url)) return null;
        String[] meta = ed2kMeta(url);
        if (meta == null) return null;
        String fname = meta[0];
        long fsize = 0;
        try { fsize = Long.parseLong(meta[1]); } catch (Exception ignore) {}
        String ehash = meta[2];
        String want = fname.substring(fname.lastIndexOf('/') + 1);
        if (want.isEmpty()) return null;
        long tEnd = System.currentTimeMillis() + timeoutMs;

        // 1) 旧任务优先: 已离线好 -> 直接定位文件, 不提交、不耗配额
        JSONObject task = queryTask(ehash);
        if (taskFinished(task)) {
            String pc = findEd2kPickcode(want, fsize,
                    Math.max(1000, Math.min(12000, tEnd - System.currentTimeMillis())));
            if (pc != null && !pc.isEmpty()) return pc;
        }

        // 2) 未离线: 提交(幂等, 重复链接返回 10008 不影响)
        JSONObject js = submitUrl(url);
        if (js != null) {
            int code = js.optInt("errcode", 0);
            // 10008=重复链接, 0/未给=正常受理; 其它错误码(空间不足/链接失效)直接放弃
            if (code != 0 && code != 10008) return null;
        }

        // 3) 轮询任务直到落盘, 再按 (文件名, 体积) 定位
        while (System.currentTimeMillis() < tEnd) {
            JSONObject t = queryTask(ehash);
            if (taskFinished(t)) {
                String pc = findEd2kPickcode(want, fsize,
                        Math.max(1000, Math.min(10000, tEnd - System.currentTimeMillis())));
                if (pc != null && !pc.isEmpty()) return pc;
            }
            sleep(3000);
        }
        return null;
    }

    /** ed2k 点集: 离线并取直链, 返回 [url, UA]; 失败 url 空。 */
    public static String[] offlineEd2kOne(String url, long timeoutMs) {
        String[] fail = {"", UA};
        String pc = offlineEd2k(url, timeoutMs);
        if (pc == null || pc.isEmpty()) return fail;
        return getDirectUrl(pc);
    }

    private static List<String[]> filterJunk(List<String[]> vids) {
        // 115 只按 sha1 内容指纹过滤；names/CJK/拉丁词是 PikPak 的口径，115 不用
        List<String[]> kept = JunkFilter.filterSha1Only(vids);
        List<String[]> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        // 保留第四位 fid（fish 的 g0 取直链要用），没有则退 pickcode
        for (String[] v : kept) {
            if (!seen.add(v[1])) continue;
            String vid = (v.length > 3 && v[3] != null && !v[3].isEmpty()) ? v[3] : v[1];
            out.add(new String[]{v[0], v[1], vid});
        }
        return out;
    }

    /** 取转码播放列表的画质档位。返回 [[画质名, m3u8地址], ...] 高→低；失败空。
     *  通道: GET webapi.115.com/files/video?pickcode=  → video_url(master m3u8) + definition_list
     *  master m3u8 自带 EXT-X-STREAM-INF 多档(RESOLUTION)。 */
    public static List<String[]> videoQualities(String pickcode) {
        List<String[]> out = new ArrayList<>();
        if (cookie.isEmpty()) loadCookie();
        if (cookie.isEmpty() || pickcode == null || pickcode.isEmpty()) return out;
        try {
            String url = VIDEO_API + "?pickcode=" + URLEncoder.encode(pickcode, "UTF-8");
            String resp = http("GET", url, null, null);
            if (resp == null) return out;
            JSONObject js = new JSONObject(resp);
            if (!js.optBoolean("state", false)) return out;
            String master = js.optString("video_url", "");
            if (master.isEmpty()) return out;
            String txt = httpText(master); // m3u8 必须保留换行，http() 的 readLine 拼接会吃掉换行
            if (txt == null || !txt.contains("#EXT-X-STREAM-INF")) return out;
            String[] lines = txt.replace("\r", "").split("\n");
            List<String> labels = new ArrayList<>();
            List<int[]> meta = new ArrayList<>();
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (!ln.startsWith("#EXT-X-STREAM-INF")) continue;
                int w = 0, h = 0;
                Matcher rm = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)").matcher(ln);
                if (rm.find()) { w = Integer.parseInt(rm.group(1)); h = Integer.parseInt(rm.group(2)); }
                for (int j = i + 1; j < lines.length; j++) {
                    String nx = lines[j].trim();
                    if (nx.isEmpty() || nx.startsWith("#")) continue;
                    labels.add(qualityName(ln, w, h));
                    meta.add(new int[]{h, w});
                    urls.add(nx.startsWith("http") ? nx : resolve(master, nx));
                    break;
                }
            }
            if (meta.isEmpty()) return out;
            Integer[] idx = new Integer[meta.size()];
            for (int i = 0; i < idx.length; i++) idx[i] = i;
            final List<int[]> fm = meta;
            java.util.Arrays.sort(idx, new java.util.Comparator<Integer>() {
                public int compare(Integer a, Integer b) { return Integer.compare(fm.get(b)[0], fm.get(a)[0]); }
            });
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int k : idx) {
                String u = urls.get(k);
                if (!seen.add(u)) continue;
                out.add(new String[]{labels.get(k), u});
            }
        } catch (Exception ignore) {
        }
        return out;
    }

    /** 画质名: 优先用 m3u8 的 NAME="..."(115 给 BD/UD/3G 等)；无 NAME 再按 RESOLUTION 推。
     *  对齐 Stripchat.py / 4k影视.py 的画质命名取法。 */
    private static String qualityName(String streamInfLine, int w, int h) {
        int i = streamInfLine.indexOf("NAME=\"");
        if (i >= 0) {
            int s = i + 6;
            int e = streamInfLine.indexOf('"', s);
            if (e > s) {
                String nm = streamInfLine.substring(s, e).trim();
                if (!nm.isEmpty()) return nm;
            }
        }
        return qualityLabel(w, h);
    }

    /** 画质标签兜底: 宽≥4000 用 NK(3840→4K/7680→8K)，否则用高 NNNP。 */
    private static String qualityLabel(int w, int h) {
        int k = w > 0 ? (int) Math.round(w / 1000.0) : 0;
        if (k >= 4) return k + "K";
        if (h > 0) return h + "P";
        return "原画";
    }

    /** 画质播放所需头: [UA, Cookie]；Cookie 空表示未登录，转码流必 403。 */
    public static String[] qualityHeaders() {
        if (cookie.isEmpty()) loadCookie();
        return new String[]{UA, cookie};
    }

    /** 按 targetName 在已离线文件里定位 pickcode；失败空串。只读列举，不提交离线。 */
    /** 按 targetName 定位 pickcode。先只读列举(零配额)；查不到再离线提交后重列(新磁力首次点集)。
     *  失败空串。 */
    public static String pickcodeOf(String magnet, String targetName) {
        String pc = pickIn(listVideosReadOnly(magnet), targetName);
        if (!pc.isEmpty()) return pc;
        return pickIn(offlineAll(magnet), targetName);
    }

    private static String pickIn(List<String[]> all, String targetName) {
        if (all == null || all.isEmpty()) return "";
        if (targetName != null && !targetName.isEmpty()) {
            String base = targetName.substring(targetName.lastIndexOf('/') + 1);
            for (String[] f : all) {
                if (f[0].equals(targetName) || f[0].equals(base) || f[0].endsWith("/" + base)) return f[1];
            }
        }
        return all.get(0)[1];
    }

    private static String resolve(String base, String rel) {
        try { return new URL(new URL(base), rel).toString(); } catch (Exception e) { return rel; }
    }

    /** 取原画直链，返回 [url, User-Agent]；失败 url 为空。 */
    public static String[] getDirectUrl(String pickcode) {
        if (cookie.isEmpty()) loadCookie();
        if (cookie.isEmpty() || pickcode == null || pickcode.isEmpty()) return new String[]{"", UA};
        try {
            long uid = 0;
            Matcher m = Pattern.compile("UID=([0-9]+)").matcher(cookie);
            if (m.find()) uid = Long.parseLong(m.group(1));
            JSONObject p = new JSONObject();
            p.put("pickcode", pickcode);
            p.put("user_id", uid);
            JSONObject inner = apiPostRsa(DOWNURL_API, p, 20000);
            if (inner == null) return new String[]{"", UA};
            JSONObject node = inner.optJSONObject(pickcode);
            if (node == null) {
                java.util.Iterator<String> it = inner.keys();
                while (it.hasNext()) {
                    JSONObject v = inner.optJSONObject(it.next());
                    if (v != null && v.has("url")) { node = v; break; }
                }
            }
            if (node == null) return new String[]{"", UA};
            Object uo = node.opt("url");
            String url = "";
            if (uo instanceof JSONObject) url = ((JSONObject) uo).optString("url", "").trim();
            else if (uo instanceof String) url = ((String) uo).trim();
            return new String[]{url, UA};
        } catch (Exception e) {
            return new String[]{"", UA};
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) {}
    }
}

package com.qr1b.orb;

import org.tukaani.xz.LZMAInputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.TreeMap;

/**
 * Downloads one day of Dukascopy 1-minute Nasdaq-100 CFD candles (USATECHIDXUSD) and turns them into
 * 5-minute rows from 07:00 to 16:00 New York time, "date,time,open,high,low,close,volume" in New York time.
 */
final class Duka {
    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final String SYMBOL = "USATECHIDXUSD";
    private static final int OPEN = 7 * 60, CLOSE = 16 * 60; // window kept, New York time

    private Duka() { }

    /** ymd like "20251203". Returns CSV rows (no header), "" when the day has no file, or throws on network errors. */
    static String day(String ymd) throws Exception {
        int y = Integer.parseInt(ymd.substring(0, 4)), m = Integer.parseInt(ymd.substring(4, 6)), d = Integer.parseInt(ymd.substring(6, 8));
        String url = String.format(Locale.US, "https://datafeed.dukascopy.com/datafeed/%s/%d/%02d/%02d/BID_candles_min_1.bi5", SYMBOL, y, m - 1, d);
        byte[] raw = download(url);
        if (raw == null || raw.length == 0) return "";
        long dayStart = ZonedDateTime.of(y, m, d, 0, 0, 0, 0, ZoneId.of("UTC")).toEpochSecond();
        return toCsv(decompress(raw), dayStart, ymd);
    }

    static byte[] decompress(byte[] raw) throws Exception {
        try (InputStream in = new LZMAInputStream(new ByteArrayInputStream(raw))) {
            return readAll(in);
        }
    }

    /** Records: int seconds from midnight UTC, int open, close, low, high (scaled), float volume; big-endian. */
    static String toCsv(byte[] data, long dayStart, String ymd) throws Exception {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        TreeMap<Integer, double[]> buckets = new TreeMap<>();
        double divisor = 0;
        while (true) {
            int secs, o, c, lo, hi;
            float vol;
            try {
                secs = in.readInt(); o = in.readInt(); c = in.readInt(); lo = in.readInt(); hi = in.readInt(); vol = in.readFloat();
            } catch (EOFException e) { break; }
            if (divisor == 0) { divisor = 1; while (o / divisor >= 60000) divisor *= 10; }
            ZonedDateTime t = Instant.ofEpochSecond(dayStart + secs).atZone(NY);
            String date = String.format(Locale.US, "%04d%02d%02d", t.getYear(), t.getMonthValue(), t.getDayOfMonth());
            int min = t.getHour() * 60 + t.getMinute();
            if (!date.equals(ymd) || min < OPEN || min >= CLOSE) continue;
            int key = min - min % 5;
            double fo = o / divisor, fc = c / divisor, fl = lo / divisor, fh = hi / divisor;
            double[] b = buckets.get(key);
            if (b == null) buckets.put(key, new double[]{fo, fh, fl, fc, vol});
            else { b[1] = Math.max(b[1], fh); b[2] = Math.min(b[2], fl); b[3] = fc; b[4] += vol; }
        }
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<Integer, double[]> e : buckets.entrySet()) {
            int k = e.getKey();
            double[] b = e.getValue();
            sb.append(ymd).append(',').append(String.format(Locale.US, "%02d%02d", k / 60, k % 60));
            for (int i = 0; i < 4; i++) sb.append(',').append(num(b[i]));
            sb.append(',').append(Math.round(b[4])).append('\n');
        }
        return sb.toString();
    }

    private static String num(double x) {
        String s = String.format(Locale.US, "%.2f", x);
        if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    private static byte[] download(String url) throws Exception {
        Exception last = null;
        for (int i = 0; i < 3; i++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36");
                int code = c.getResponseCode();
                if (code == 404) return null;
                if (code / 100 != 2) throw new Exception("HTTP " + code);
                return readAll(c.getInputStream());
            } catch (Exception e) {
                last = e;
                Thread.sleep(1500L * (i + 1));
            } finally { if (c != null) c.disconnect(); }
        }
        throw last;
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}

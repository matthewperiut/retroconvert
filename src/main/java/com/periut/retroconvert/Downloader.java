package com.periut.retroconvert;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** The one place bytes come in from the network. */
final class Downloader {
	private Downloader() {
	}

	/**
	 * @param timeoutMillis connect and per-read timeout; launch must not hang on a slow host
	 */
	static byte[] get(String url, int timeoutMillis, Converter.Log log) throws IOException {
		HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
		connection.setConnectTimeout(timeoutMillis);
		connection.setReadTimeout(timeoutMillis);
		connection.setRequestProperty("User-Agent", "RetroConvert");
		try {
			if (connection.getResponseCode() != 200) {
				throw new IOException("HTTP " + connection.getResponseCode() + " for " + url);
			}
			InputStream in = connection.getInputStream();
			try {
				return read(in, url.substring(url.lastIndexOf('/') + 1), connection.getContentLength(), log);
			} finally {
				in.close();
			}
		} finally {
			connection.disconnect();
		}
	}

	static byte[] readAll(InputStream in) throws IOException {
		return read(in, null, -1, null);
	}

	/** says how far along a slow download is, so it does not look like a hung game */
	private static byte[] read(InputStream in, String name, int total, Converter.Log log) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
		byte[] buffer = new byte[16384];
		long report = System.nanoTime() + 5_000_000_000L;
		int read;
		while ((read = in.read(buffer)) > 0) {
			out.write(buffer, 0, read);
			if (log != null && System.nanoTime() > report) {
				report += 5_000_000_000L;
				log.info("RetroConvert: " + name + " " + (out.size() >> 10) + " KiB"
						+ (total > 0 ? " of " + (total >> 10) + " KiB" : ""));
			}
		}
		return out.toByteArray();
	}
}

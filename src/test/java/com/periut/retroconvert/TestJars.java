package com.periut.retroconvert;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** Synthetic babric mods, a fake maven, and the real token map. */
final class TestJars {
	/** babric intermediary names that exist in b1.7.3: World and one of its methods' owners */
	static final String BABRIC_WORLD = "net/minecraft/class_18";

	static TokenMap tokens() throws IOException {
		try (InputStream in = TokenMap.class.getResourceAsStream("/retroconvert/babric-to-calamus-b1.7.3.tsv")) {
			return TokenMap.load(in);
		}
	}

	static byte[] zip(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			for (Map.Entry<String, byte[]> e : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(e.getKey()));
				zip.write(e.getValue());
			}
		}
		return out.toByteArray();
	}

	static byte[] utf8(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	/** an empty class with one field of each given type */
	static byte[] holder(String name, String... fieldTypes) {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
		int i = 0;
		for (String type : fieldTypes) {
			writer.visitField(Opcodes.ACC_PUBLIC, "value" + i++, "L" + type + ";", null, null).visitEnd();
		}
		writer.visitEnd();
		return writer.toByteArray();
	}

	/** a babric mod whose one class refers to {@code minecraftClass} */
	static byte[] mod(String id, String version, String minecraftClass) throws IOException {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("fabric.mod.json",
				utf8("{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version + "\"}"));
		entries.put("example/Holder.class", holder("example/Holder", minecraftClass));
		return zip(entries);
	}

	/** serves whatever was published, as the maven does: metadata, jars and .sha512 sidecars */
	static final class Maven implements Upstream.Fetcher {
		final Map<String, byte[]> files = new HashMap<>();
		private final Map<String, StringBuilder> versions = new HashMap<>();
		boolean down;
		int requests;

		void publish(Upstream.Mod mod, String version, byte[] jar) throws Exception {
			String group = mod == Upstream.STATION_API ? "net/modificationstation/" : "net/glasslauncher/mods/";
			String base = Upstream.MAVEN + group + mod.artifact + "/";
			String url = base + version + "/" + mod.artifact + "-" + version + ".jar";
			files.put(url, jar);
			StringBuilder hex = new StringBuilder();
			for (byte b : MessageDigest.getInstance("SHA-512").digest(jar)) {
				hex.append(String.format("%02x", b & 0xff));
			}
			files.put(url + ".sha512", utf8(hex.toString()));
			StringBuilder list = versions.computeIfAbsent(base, k -> new StringBuilder());
			list.append("<version>").append(version).append("</version>");
			files.put(base + "maven-metadata.xml", utf8("<versions>" + list + "</versions>"));
		}

		@Override
		public byte[] get(String url, int timeoutMillis) throws IOException {
			requests++;
			if (down) {
				throw new java.net.UnknownHostException("offline");
			}
			byte[] data = files.get(url);
			if (data == null) {
				throw new IOException("HTTP 404 for " + url);
			}
			return data;
		}
	}

	static final Converter.Log QUIET = new Converter.Log() {
		@Override
		public void info(String message) {
		}

		@Override
		public void warn(String message, Throwable t) {
		}
	};
}

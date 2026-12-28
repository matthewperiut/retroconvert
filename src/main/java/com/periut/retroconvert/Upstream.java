package com.periut.retroconvert;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The babric mods RetroConvert keeps current: finds the newest release on the
 * glass-launcher maven, downloads it (checksummed and cached), converts it,
 * and only hands it over once it passes {@link Verifier}. A release that does
 * not fit is named in config/retroconvert/upstream/ and the next older one is
 * used instead.
 */
final class Upstream {
	/** bump when conversion output changes: installed and rejected builds are then redone */
	static final int PIPELINE = 2;
	/** jar entry recording which upstream build a converted jar is */
	static final String MARKER = "retroconvert.upstream";

	static final String MAVEN = "https://maven.glass-launcher.net/releases/";
	private static final String CENTRAL = "https://repo1.maven.org/maven2/";

	static final class Mod {
		final String id;
		final String artifact;
		private final String path;

		private Mod(String id, String group, String artifact) {
			this.id = id;
			this.artifact = artifact;
			this.path = group + "/" + artifact + "/";
		}
	}

	static final Mod STATION_API = new Mod("stationapi", "net/modificationstation", "StationAPI");
	static final Mod GCAPI = new Mod("gcapi3", "net/glasslauncher/mods", "GlassConfigAPI");
	/** GCAPI links against it without declaring it */
	static final Mod GLASS_NETWORKING = new Mod("glassnetworking", "net/glasslauncher/mods", "glass-networking");
	/** GCAPI before glass-networking: installing the former asks for the latter */
	static final Mod[] MODS = { STATION_API, GCAPI, GLASS_NETWORKING };

	/**
	 * Babric's launch profile puts Guava 31 and commons-lang3 3.12 on the
	 * classpath; ornithe's has Guava 17 and lang3 3.1. Jars that use either get
	 * these nested (nested jars take precedence over game libraries).
	 */
	private static final String[][] LIBRARIES = {
			// referenced package, group, artifact, version, sha512
			{ "com/google/common/", "com/google/guava", "guava", "33.5.0-jre",
					"994a4dbcbd8e528ad3b4a7acf49b631a40dcebb03d9a8f5e1d3b74351f805f77774e9a19f7233e42036cb415b7838710f207ac1e18335e4a219b7f99ea22a44f" },
			{ "com/google/common/", "com/google/guava", "failureaccess", "1.0.3",
					"72be228e7805da5623e42bf024ded7d9147023c66b22f4dbd04ac6898201af46ee82e1f92ea51eb0595f1b49151c4b8ecb862653d4906c17609c42544ee97abf" },
			{ "org/apache/commons/lang3/", "org/apache/commons", "commons-lang3", "3.17.0",
					"dfd5ff7fe7f852b9caabc81e5a00e20616f98405085f059b64dc2121feb5fa6cb327e11a3d2f954c079811c31f6fd484e90f932d45078796fbfa7dbf1f1eb5aa" },
	};

	/** how many releases to try converting before giving up */
	private static final int ATTEMPTS = 3;

	interface Fetcher {
		byte[] get(String url, int timeoutMillis) throws IOException;
	}

	static final class Build {
		final String version;
		final byte[] jar;

		Build(String version, byte[] jar) {
			this.version = version;
			this.jar = jar;
		}
	}

	private final Path cache;
	private final JarConverter converter;
	private final Verifier.Platform platform;
	private final Converter.Log log;
	private final Fetcher fetcher;
	/** hosts that failed on the network, so one launch waits for each only once */
	private final java.util.Set<String> unreachable = new java.util.HashSet<String>();

	Upstream(Path cache, JarConverter converter, Verifier.Platform platform, Converter.Log log, Fetcher fetcher) {
		this.cache = cache;
		this.converter = converter;
		this.platform = platform;
		this.log = log;
		this.fetcher = fetcher;
	}

	static Mod mod(String id) {
		for (Mod mod : MODS) {
			if (mod.id.equals(id)) {
				return mod;
			}
		}
		return null;
	}

	static String key(Mod mod, String version) {
		return mod.artifact + " " + version + " " + PIPELINE;
	}

	static String outputName(Mod mod, String version) {
		return mod.artifact + "-" + version + "-ornithe.jar";
	}

	// ---------- versions ----------

	/** release, alpha, beta and rc versions; anything with build metadata ("+gen2") is not a babric release */
	private static final Pattern RELEASE = Pattern
			.compile("(\\d+(?:\\.\\d+)*)(?:-(alpha|beta|rc)(?:\\.(\\d+(?:\\.\\d+)*))?)?");

	static boolean isRelease(String version) {
		return RELEASE.matcher(version).matches();
	}

	/** both must satisfy {@link #isRelease} */
	static int compare(String a, String b) {
		Matcher x = RELEASE.matcher(a);
		Matcher y = RELEASE.matcher(b);
		if (!x.matches() || !y.matches()) {
			throw new IllegalArgumentException(a + " / " + b);
		}
		int result = compareNumbers(x.group(1), y.group(1));
		if (result == 0) {
			result = stage(x.group(2)) - stage(y.group(2));
		}
		return result != 0 ? result : compareNumbers(x.group(3), y.group(3));
	}

	private static int stage(String name) {
		return name == null ? 3 : name.equals("rc") ? 2 : name.equals("beta") ? 1 : 0;
	}

	private static int compareNumbers(String a, String b) {
		String[] x = a == null ? new String[0] : a.split("\\.");
		String[] y = b == null ? new String[0] : b.split("\\.");
		for (int i = 0; i < Math.max(x.length, y.length); i++) {
			int result = Integer.compare(i < x.length ? Integer.parseInt(x[i]) : 0,
					i < y.length ? Integer.parseInt(y[i]) : 0);
			if (result != 0) {
				return result;
			}
		}
		return 0;
	}

	private static final Comparator<String> NEWEST_FIRST = new Comparator<String>() {
		@Override
		public int compare(String a, String b) {
			return Upstream.compare(b, a);
		}
	};

	/** newest first; the last fetched list when offline, empty when there never was one */
	List<String> versions(Mod mod) throws IOException {
		Path cached = cache.resolve(mod.artifact + "-maven-metadata.xml");
		byte[] data = null;
		if (!unreachable.contains(host(MAVEN))) {
			try {
				data = fetcher.get(MAVEN + mod.path + "maven-metadata.xml", 5_000);
				write(cached, data);
			} catch (IOException ex) {
				unreachable.add(host(MAVEN));
				log.info("RetroConvert: cannot reach " + MAVEN + " (" + ex.getMessage() + "); using the cache");
			}
		}
		if (data == null) {
			if (!Files.isRegularFile(cached)) {
				return new ArrayList<String>();
			}
			data = Files.readAllBytes(cached);
		}
		List<String> versions = new ArrayList<String>();
		Matcher m = Pattern.compile("<version>([^<]+)</version>").matcher(new String(data, StandardCharsets.UTF_8));
		while (m.find()) {
			if (isRelease(m.group(1))) {
				versions.add(m.group(1));
			}
		}
		Collections.sort(versions, NEWEST_FIRST);
		return versions;
	}

	// ---------- downloads ----------

	private static String sha512(byte[] data) {
		try {
			StringBuilder hex = new StringBuilder(128);
			for (byte b : MessageDigest.getInstance("SHA-512").digest(data)) {
				hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
			}
			return hex.toString();
		} catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	private static void write(Path path, byte[] data) throws IOException {
		Files.createDirectories(path.getParent());
		Path tmp = path.resolveSibling(path.getFileName() + ".part");
		Files.write(tmp, data);
		Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
	}

	/**
	 * @param expected the pinned sha512, or null to take the one published next
	 *     to the file (remembered beside the cached copy)
	 */
	private byte[] download(String url, String fileName, String expected) throws IOException {
		Path file = cache.resolve(fileName);
		Path sum = cache.resolve(fileName + ".sha512");
		if (Files.isRegularFile(file)) {
			String known = expected != null ? expected
					: Files.isRegularFile(sum) ? new String(Files.readAllBytes(sum), StandardCharsets.UTF_8) : null;
			byte[] data = Files.readAllBytes(file);
			if (sha512(data).equals(known)) {
				return data;
			}
			log.info("RetroConvert: cached " + fileName + " is damaged; fetching it again");
		}
		if (unreachable.contains(host(url))) {
			throw new IOException(fileName + " is not cached and the network is unavailable");
		}
		try {
			if (expected == null) {
				expected = new String(fetcher.get(url + ".sha512", 10_000), StandardCharsets.UTF_8).trim()
						.split("\\s+")[0].toLowerCase(java.util.Locale.ROOT);
			}
			log.info("RetroConvert: downloading " + url);
			byte[] data = fetcher.get(url, 30_000);
			if (!sha512(data).equals(expected)) {
				throw new IOException("checksum mismatch for " + url);
			}
			write(sum, expected.getBytes(StandardCharsets.UTF_8));
			write(file, data);
			return data;
		} catch (java.net.UnknownHostException | java.net.SocketTimeoutException | java.net.ConnectException ex) {
			unreachable.add(host(url));
			throw ex;
		}
	}

	private static String host(String url) {
		return url.substring(0, url.indexOf('/', "https://".length()));
	}

	// ---------- building ----------

	/**
	 * The newest babric release of {@code mod} that converts and verifies.
	 *
	 * @param installedVersion the upstream version already installed as a
	 *     converted jar, or null
	 * @param installedKey that jar's marker, or null
	 * @param local the player's own babric jar of this mod, or null. Its version
	 *     competes with the releases (the maven copy is preferred for the same
	 *     version), and it is the last resort when nothing else can be had.
	 * @return null when the installed jar is already the best there is
	 * @throws IOException when there is nothing installed and nothing obtainable
	 */
	Build best(Mod mod, String installedVersion, String installedKey, byte[] local) throws IOException {
		List<String> order = versions(mod);
		String localVersion = local == null ? null : version(local);
		boolean unreleased = localVersion != null && isRelease(localVersion) && !order.contains(localVersion);
		if (unreleased) {
			order.add(localVersion);
			Collections.sort(order, NEWEST_FIRST);
		}
		int attempts = 0;
		for (String version : order) {
			String key = key(mod, version);
			if (key.equals(installedKey)
					|| installedVersion != null && isRelease(installedVersion) && compare(version, installedVersion) < 0) {
				return null; // never downgrade what already works
			}
			Path rejected = cache.resolve(key.replace(' ', '-') + ".rejected.txt");
			if (Files.isRegularFile(rejected)) {
				log.info("RetroConvert: holding back " + mod.artifact + " " + version
						+ ", which does not fit ornithe; see " + rejected);
				continue;
			}
			if (attempts == ATTEMPTS) {
				break;
			}
			try {
				byte[] raw;
				try {
					raw = unreleased && version.equals(localVersion) ? local
							: download(MAVEN + mod.path + version + "/" + mod.artifact + "-" + version + ".jar",
									mod.artifact + "-" + version + ".jar", null);
				} catch (IOException ex) {
					if (!version.equals(localVersion)) {
						throw ex;
					}
					raw = local;
				}
				attempts++;
				byte[] converted = convert(mod, version, raw);
				Verifier.Report report = Verifier.verify(
						Collections.singletonMap(outputName(mod, version), converted), platform);
				if (report.ok()) {
					return new Build(version, converted);
				}
				StringBuilder text = new StringBuilder();
				for (String error : report.errors) {
					text.append(error).append('\n');
				}
				write(rejected, text.toString().getBytes(StandardCharsets.UTF_8));
				log.warn("RetroConvert: " + mod.artifact + " " + version + " does not fit ornithe ("
						+ report.errors.size() + " problem(s), all listed in " + rejected + "):\n  "
						+ first(report.errors, 10), null);
			} catch (IOException ex) {
				log.warn("RetroConvert: cannot use " + mod.artifact + " " + version + ": " + ex.getMessage(), null);
			} catch (RuntimeException ex) {
				log.warn("RetroConvert: converting " + mod.artifact + " " + version + " failed", ex);
			}
		}
		if (installedKey != null || installedVersion != null) {
			return null;
		}
		if (localVersion != null) {
			log.warn("RetroConvert: no " + mod.artifact + " release could be verified; converting your own "
					+ localVersion + " jar unchecked", null);
			return new Build(localVersion, convert(mod, localVersion, local));
		}
		throw new IOException("no usable " + mod.artifact + " release, and none cached");
	}

	private static String first(java.util.Collection<String> lines, int limit) {
		StringBuilder text = new StringBuilder();
		int count = 0;
		for (String line : lines) {
			if (count++ == limit) {
				return text.append("...").toString();
			}
			text.append(line).append("\n  ");
		}
		return text.toString().trim();
	}

	private static String version(byte[] jar) throws IOException {
		byte[] json = JarConverter.readEntries(new ByteArrayInputStream(jar)).get("fabric.mod.json");
		Object parsed = json == null ? null : MiniJson.parse(new String(json, StandardCharsets.UTF_8));
		Object version = parsed instanceof Map ? ((Map<?, ?>) parsed).get("version") : null;
		return version == null ? null : String.valueOf(version);
	}

	/** remap, add the libraries babric would have provided, and mark the result */
	private byte[] convert(Mod mod, String version, byte[] raw) throws IOException {
		Map<String, byte[]> entries = JarConverter.readEntries(new ByteArrayInputStream(raw));
		if (JarConverter.detect(entries) == JarConverter.Kind.ORNITHE) {
			throw new IOException(mod.artifact + " " + version + " is not a babric jar");
		}
		Map<String, byte[]> converted = JarConverter.readEntries(new ByteArrayInputStream(converter.convert(entries)));
		List<Object> nested = new ArrayList<Object>();
		for (String[] library : LIBRARIES) {
			if (!references(converted, library[0])) {
				continue;
			}
			String id = (library[1].replace('/', '_') + "_" + library[2]).toLowerCase(java.util.Locale.ROOT);
			if (!dropOlder(converted, id, library[3])) {
				continue; // the mod already nests one at least as new
			}
			String file = library[2] + "-" + library[3] + ".jar";
			byte[] jar = download(CENTRAL + library[1] + "/" + library[2] + "/" + library[3] + "/" + file, file,
					library[4]);
			String path = "META-INF/jars/" + file;
			converted.put(path, asMod(jar, id, library[3]));
			nested.add(Collections.singletonMap("file", path));
		}
		if (!nested.isEmpty()) {
			declareNested(converted, nested);
		}
		converted.put(MARKER, key(mod, version).getBytes(StandardCharsets.UTF_8));
		return zip(converted);
	}

	private static boolean references(Map<String, byte[]> entries, String prefix) throws IOException {
		for (Map.Entry<String, byte[]> e : entries.entrySet()) {
			if (e.getValue() == null) {
				continue;
			}
			if (e.getKey().endsWith(".class")) {
				if (new String(e.getValue(), StandardCharsets.ISO_8859_1).contains(prefix)) {
					return true;
				}
			} else if (e.getKey().endsWith(".jar")
					&& references(JarConverter.readEntries(new ByteArrayInputStream(e.getValue())), prefix)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Removes nested copies of library {@code id} older than {@code version}: the
	 * loader would ignore them anyway.
	 *
	 * @return false when a copy at least as new stays
	 */
	private static boolean dropOlder(Map<String, byte[]> entries, String id, String version) throws IOException {
		boolean wanted = true;
		for (java.util.Iterator<Map.Entry<String, byte[]>> it = entries.entrySet().iterator(); it.hasNext();) {
			Map.Entry<String, byte[]> e = it.next();
			if (!e.getKey().startsWith("META-INF/jars/") || !e.getKey().endsWith(".jar")) {
				continue;
			}
			byte[] json = JarConverter.readEntries(new ByteArrayInputStream(e.getValue())).get("fabric.mod.json");
			Object mod = json == null ? null : MiniJson.parse(new String(json, StandardCharsets.UTF_8));
			if (!(mod instanceof Map) || !id.equals(((Map<?, ?>) mod).get("id"))) {
				continue;
			}
			// "33.2.1-jre": only the numbers matter
			if (Upstream.compare(String.valueOf(((Map<?, ?>) mod).get("version")).split("[-+]")[0],
					version.split("[-+]")[0]) < 0) {
				it.remove();
			} else {
				wanted = false;
			}
		}
		return wanted;
	}

	/** appends to the "jars" list of fabric.mod.json */
	@SuppressWarnings("unchecked")
	private static void declareNested(Map<String, byte[]> entries, List<Object> nested) {
		Map<String, Object> mod = (Map<String, Object>) MiniJson
				.parse(new String(entries.get("fabric.mod.json"), StandardCharsets.UTF_8));
		List<Object> jars = new ArrayList<Object>();
		if (mod.get("jars") instanceof List) {
			jars.addAll((List<Object>) mod.get("jars"));
		}
		for (java.util.Iterator<Object> it = jars.iterator(); it.hasNext();) {
			Object jar = it.next();
			if (!(jar instanceof Map) || !entries.containsKey(((Map<?, ?>) jar).get("file"))) {
				it.remove();
			}
		}
		jars.addAll(nested);
		mod.put("jars", jars);
		entries.put("fabric.mod.json", MiniJson.write(mod).getBytes(StandardCharsets.UTF_8));
	}

	/** gives a plain library the fabric.mod.json loom would, so the loader accepts it nested */
	private static byte[] asMod(byte[] jar, String id, String version) throws IOException {
		Map<String, byte[]> entries = JarConverter.readEntries(new ByteArrayInputStream(jar));
		Map<String, Object> mod = new LinkedHashMap<String, Object>();
		mod.put("schemaVersion", 1);
		mod.put("id", id);
		mod.put("version", version);
		mod.put("custom", Collections.singletonMap("fabric-loom:generated", Boolean.TRUE));
		entries.put("fabric.mod.json", MiniJson.write(mod).getBytes(StandardCharsets.UTF_8));
		return zip(entries);
	}

	private static byte[] zip(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 16);
		ZipOutputStream zip = new ZipOutputStream(out);
		for (Map.Entry<String, byte[]> e : entries.entrySet()) {
			ZipEntry entry = new ZipEntry(e.getKey());
			entry.setTime(315532800000L); // same input, same bytes
			zip.putNextEntry(entry);
			if (e.getValue() != null) {
				zip.write(e.getValue());
			}
			zip.closeEntry();
		}
		zip.close();
		return out.toByteArray();
	}
}

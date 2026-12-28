package com.periut.retroconvert;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Scans the mods folder, converts every newly seen babric jar to ornithe
 * intermediaries, moves the original into config/retroconvert/originals/, and
 * records everything in config/retroconvert/cache.json.
 *
 * Two-phase design: all conversion work (bytecode rewriting, downloads) is
 * STAGED to temp files first; the mods folder is only mutated in a final
 * commit pass. The loader's grip on the jars (a hard lock on Windows) is
 * released only if a move actually fails — and since releasing it closes the
 * mod classloader, nothing after that point may lazy-load classes through it
 * (log4j included; the host's Log impl must be failsafe).
 */
public final class Converter {
	public static final class Result {
		public int scanned;
		public int converted;
		public int alreadyOrnithe;
		public int neutral;
		public int skippedKnown;
		public int failed;
		public final List<String> convertedNames = new ArrayList<String>();
		public final List<String> pendingSwaps = new ArrayList<String>();
	}

	public interface Log {
		void info(String message);

		void warn(String message, Throwable t);
	}

	/** a staged mods-folder mutation, applied during the final commit pass */
	private static final class Planned {
		/** null for a pure install */
		final Path original;
		final Path backupTarget;
		/** null for archive-only (superseded by another jar of the same mod) */
		final Path tmpPath;
		final Path outPath;
		/** registry keys to roll back if this swap hard-fails */
		final String[] hashes;
		final String label;

		Planned(Path original, Path backupTarget, Path tmpPath, Path outPath, String[] hashes, String label) {
			this.original = original;
			this.backupTarget = backupTarget;
			this.tmpPath = tmpPath;
			this.outPath = outPath;
			this.hashes = hashes;
			this.label = label;
		}
	}

	private final Path modsDir;
	private final Path registryPath;
	private final Path backupDir;
	private final Log log;
	private final boolean reverse;
	private LockReleaser lockReleaser;
	private Verifier.Platform platform;
	private Upstream.Fetcher fetcher = new Upstream.Fetcher() {
		@Override
		public byte[] get(String url, int timeoutMillis) throws IOException {
			return Downloader.get(url, timeoutMillis, Converter.this.log);
		}
	};
	private final List<Planned> planned = new ArrayList<Planned>();
	private final java.util.Set<Path> plannedTargets = new java.util.HashSet<Path>();

	/**
	 * Asks the host to release file locks on the mods folder (fabric loader's
	 * open jar handles). Only set in mod mode — the agent and the CLI run
	 * before anything could hold a lock.
	 */
	public interface LockReleaser {
		boolean releaseLocks();
	}

	/** @param configBaseDir usually {@code config/retroconvert}; holds cache.json and originals/ */
	public Converter(Path modsDir, Path configBaseDir, Log log) {
		this(modsDir, configBaseDir, log, false);
	}

	/**
	 * @param reverse convert ornithe (calamus gen2) jars back to babric instead of
	 *     the default babric -> ornithe. The reverse direction skips the
	 *     accessoryapi package move and the upstream-managed mods, both of
	 *     which are forward-only.
	 */
	public Converter(Path modsDir, Path configBaseDir, Log log, boolean reverse) {
		this.modsDir = modsDir;
		this.registryPath = configBaseDir.resolve("cache.json");
		this.backupDir = configBaseDir.resolve("originals");
		this.log = log;
		this.reverse = reverse;
	}

	/** test seam: where upstream builds come from and what they are verified against */
	void setUpstreamSources(Upstream.Fetcher fetcher, Verifier.Platform platform) {
		this.fetcher = fetcher;
		this.platform = platform;
	}

	public void setLockReleaser(LockReleaser lockReleaser) {
		this.lockReleaser = lockReleaser;
	}

	public Result run() throws IOException {
		Result result = new Result();
		TokenMap tokenMap;
		InputStream mappingsIn = Converter.class.getResourceAsStream("/retroconvert/babric-to-calamus-b1.7.3.tsv");
		if (mappingsIn == null) {
			throw new IOException("bundled mapping resource missing");
		}
		try {
			tokenMap = TokenMap.load(mappingsIn, reverse);
		} finally {
			mappingsIn.close();
		}
		JarConverter converter = new JarConverter(tokenMap, reverse);
		Registry registry = Registry.load(registryPath);

		List<Path> jars = new ArrayList<Path>();
		if (Files.isDirectory(modsDir)) {
			DirectoryStream<Path> stream = Files.newDirectoryStream(modsDir, "*.jar");
			try {
				for (Path path : stream) {
					if (Files.isRegularFile(path)) {
						jars.add(path);
					}
				}
			} finally {
				stream.close();
			}
		}

		// clear leftovers from an interrupted previous run
		cleanStaleTemp();

		java.util.Set<Path> managed = new java.util.HashSet<Path>();
		if (!reverse) {
			manageUpstream(jars, converter, registry, result, managed);
		}

		for (Path jar : jars) {
			result.scanned++;
			if (managed.contains(jar)) {
				continue;
			}
			try {
				processJar(jar, converter, registry, result);
			} catch (Exception ex) {
				result.failed++;
				log.warn("RetroConvert failed to process " + jar.getFileName(), ex);
			}
		}

		// all staging done; now mutate the mods folder in one go
		commit(registry, result);

		if (registry.isDirty()) {
			registry.save(registryPath);
		}
		return result;
	}

	/**
	 * Applies every staged swap. Moves are tried plainly first (on POSIX they
	 * just work even while the loader holds the jars); only an actual failure
	 * (Windows lock) makes the host release the loader's grip, after which the
	 * moves are retried. A helper process is the last resort.
	 */
	private void commit(Registry registry, Result result) {
		boolean releaseAttempted = false;
		for (Planned swap : planned) {
			try {
				Files.createDirectories(backupDir);
				if (swap.original == null) {
					Files.move(swap.tmpPath, swap.outPath);
					continue;
				}
				boolean moved = quietMove(swap.original, swap.backupTarget);
				if (!moved && lockReleaser != null && !releaseAttempted) {
					releaseAttempted = true;
					lockReleaser.releaseLocks();
					moved = quietMove(swap.original, swap.backupTarget);
				}
				if (moved) {
					if (swap.tmpPath != null) {
						Files.move(swap.tmpPath, swap.outPath);
					}
					continue;
				}
				// still held (antivirus, exotic loader): copy the backup now and
				// let a helper process finish once this JVM exits
				Files.copy(swap.original, swap.backupTarget, StandardCopyOption.REPLACE_EXISTING);
				boolean spawned = swap.tmpPath != null
						? SwapHelper.spawn(swap.original, swap.tmpPath, swap.outPath, log)
						: SwapHelper.spawnDelete(swap.original, log);
				if (spawned) {
					result.pendingSwaps.add(swap.original.getFileName().toString());
				} else {
					rollback(swap, registry, result);
				}
			} catch (IOException ex) {
				log.warn("RetroConvert: could not commit " + swap.label, ex);
				rollback(swap, registry, result);
			}
		}
		planned.clear();
		plannedTargets.clear();
	}

	private void rollback(Planned swap, Registry registry, Result result) {
		try {
			if (swap.tmpPath != null) {
				Files.deleteIfExists(swap.tmpPath);
			}
			if (swap.backupTarget != null) {
				Files.deleteIfExists(swap.backupTarget);
			}
		} catch (IOException ignored) {
		}
		for (String hash : swap.hashes) {
			registry.remove(hash);
		}
		result.converted--;
		result.failed++;
		result.convertedNames.remove(swap.label);
		log.warn("RetroConvert: could not apply " + swap.label + "; leaving the mods folder as it was", null);
	}

	private static boolean quietMove(Path from, Path to) {
		try {
			Files.move(from, to);
			return true;
		} catch (IOException locked) {
			return false;
		}
	}

	private void processJar(Path jar, JarConverter converter, Registry registry, Result result) throws IOException {
		String fileName = jar.getFileName().toString();
		// Never touch RetroConvert itself: its own constant pool contains babric
		// token literals (regexes, the accessoryapi package constant) and would
		// both false-positive the detector and get corrupted by a conversion.
		if (fileName.toLowerCase(java.util.Locale.ROOT).contains("retroconvert")) {
			result.skippedKnown++;
			return;
		}
		byte[] jarBytes = Files.readAllBytes(jar);
		String hash = Registry.sha256(jarBytes);

		Registry.Entry known = registry.get(hash);
		if (known != null) {
			result.skippedKnown++;
			if (!fileName.equals(known.file)) { // renamed by the user; keep registry readable
				known.file = fileName;
				registry.put(hash, known);
			}
			return;
		}

		Map<String, byte[]> entries = JarConverter.readEntries(new java.io.ByteArrayInputStream(jarBytes));
		if (!entries.containsKey("fabric.mod.json")) {
			result.neutral++;
			registry.put(hash, new Registry.Entry(fileName, "not-a-fabric-mod", null, System.currentTimeMillis()));
			return;
		}
		if ("retroconvert".equals(modId(entries.get("fabric.mod.json")))) { // renamed copy of ourselves
			result.skippedKnown++;
			return;
		}

		JarConverter.Kind kind = JarConverter.detect(entries);
		// forward converts babric jars; reverse converts ornithe jars. The other
		// intermediary kind is "already in the target form" — leave it alone.
		JarConverter.Kind convertKind = reverse ? JarConverter.Kind.ORNITHE : JarConverter.Kind.BABRIC;
		if (kind == JarConverter.Kind.NEUTRAL) {
			result.neutral++;
			registry.put(hash, new Registry.Entry(fileName, Registry.STATUS_NEUTRAL, null, System.currentTimeMillis()));
			return;
		}
		if (kind != convertKind) {
			result.alreadyOrnithe++;
			registry.put(hash, new Registry.Entry(fileName, Registry.STATUS_ORNITHE, null, System.currentTimeMillis()));
			return;
		}

		log.info("RetroConvert: converting " + (reverse ? "ornithe mod " + fileName + " to babric intermediaries"
				: "babric mod " + fileName + " to ornithe intermediaries"));
		byte[] convertedBytes = converter.convert(entries);
		String outName = outputName(fileName, reverse);
		Path outPath = uniqueTarget(modsDir, outName);
		Path tmpPath = modsDir.resolve(outPath.getFileName() + ".retroconvert.tmp");
		Files.write(tmpPath, convertedBytes);

		String outHash = Registry.sha256(convertedBytes);
		long now = System.currentTimeMillis();
		registry.put(hash, new Registry.Entry(fileName, Registry.STATUS_CONVERTED, outPath.getFileName().toString(), now));
		registry.put(outHash, new Registry.Entry(outPath.getFileName().toString(), Registry.STATUS_OUTPUT, fileName, now));
		result.converted++;
		String label = fileName + " -> " + outPath.getFileName();
		result.convertedNames.add(label);
		planned.add(new Planned(jar, uniqueTarget(backupDir, fileName), tmpPath, outPath,
				new String[] { hash, outHash }, label));
	}

	// ---------- mods converted from their newest babric release ----------

	/** one jar in mods/ carrying the id of an upstream-managed mod */
	private static final class Installed {
		Path path;
		byte[] bytes;
		String hash;
		/** not yet converted */
		boolean babric;
		/** {@link Upstream#MARKER} content, when we built it from a release */
		String marker;
		/** babric, or produced or downloaded by RetroConvert; anything else is the player's */
		boolean ours;
	}

	/**
	 * StationAPI, GCAPI and glass-networking: whatever babric (or earlier
	 * RetroConvert) jar is installed is replaced by a conversion of the newest
	 * release, on this launch and every later one.
	 */
	private void manageUpstream(List<Path> jars, JarConverter converter, Registry registry, Result result,
			java.util.Set<Path> handled) {
		Map<Upstream.Mod, List<Installed>> found = new java.util.HashMap<Upstream.Mod, List<Installed>>();
		for (Path jar : jars) {
			try {
				collectManaged(jar, registry, found);
			} catch (Exception ex) {
				log.warn("RetroConvert: could not inspect " + jar.getFileName(), ex);
			}
		}
		if (found.isEmpty()) {
			return;
		}

		Verifier.Platform verifyAgainst = platform;
		Upstream upstream;
		try {
			if (verifyAgainst == null) {
				verifyAgainst = Verifier.runtime(Converter.class.getClassLoader());
			}
			upstream = new Upstream(registryPath.resolveSibling("upstream"), converter, verifyAgainst, log, fetcher);
		} catch (IOException ex) {
			log.warn("RetroConvert: cannot update upstream mods", ex);
			return;
		}

		boolean needsNetworking = false;
		for (Upstream.Mod mod : Upstream.MODS) {
			List<Installed> installed = found.containsKey(mod) ? found.get(mod) : new ArrayList<Installed>();
			List<Installed> ours = new ArrayList<Installed>();
			for (Installed jar : installed) {
				if (jar.ours) {
					ours.add(jar);
				}
			}
			if (ours.size() < installed.size()) {
				// the player provides this mod themselves; our copies would be duplicates
				for (Installed jar : ours) {
					archive(jar, registry, result, handled, "superseded by your own " + mod.artifact + " jar");
				}
				continue;
			}
			if (ours.isEmpty() && !(mod == Upstream.GLASS_NETWORKING && needsNetworking)) {
				continue;
			}

			Installed current = null;
			Installed local = null;
			for (Installed jar : ours) {
				if (jar.marker != null && current == null) {
					current = jar;
				} else if (jar.babric && local == null) {
					local = jar;
				}
			}
			String[] marked = current == null ? new String[0] : current.marker.split(" ");
			Upstream.Build build;
			try {
				build = upstream.best(mod, marked.length == 3 ? marked[1] : null,
						current == null ? null : current.marker, local == null ? null : local.bytes);
			} catch (Exception ex) {
				log.warn("RetroConvert: could not get " + mod.artifact + " (" + ex.getMessage() + ")", null);
				continue; // babric jars still get the plain conversion below
			}

			try {
				if (build == null) {
					for (Installed jar : ours) {
						if (jar != current) {
							archive(jar, registry, result, handled, "superseded by " + current.path.getFileName());
						}
					}
					handled.add(current.path);
				} else {
					install(mod, build, ours, registry, result, handled);
				}
				needsNetworking |= mod == Upstream.GCAPI;
			} catch (IOException ex) {
				log.warn("RetroConvert: could not install " + mod.artifact, ex);
			}
		}
	}

	private void collectManaged(Path jar, Registry registry, Map<Upstream.Mod, List<Installed>> found)
			throws IOException {
		if (jar.getFileName().toString().toLowerCase(java.util.Locale.ROOT).contains("retroconvert")) {
			return;
		}
		Upstream.Mod mod;
		java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile());
		try {
			java.util.zip.ZipEntry json = zip.getEntry("fabric.mod.json");
			mod = json == null ? null : Upstream.mod(modId(Downloader.readAll(zip.getInputStream(json))));
		} finally {
			zip.close();
		}
		if (mod == null) {
			return;
		}
		Installed installed = new Installed();
		installed.path = jar;
		installed.bytes = Files.readAllBytes(jar);
		installed.hash = Registry.sha256(installed.bytes);
		Map<String, byte[]> entries = JarConverter.readEntries(new java.io.ByteArrayInputStream(installed.bytes));
		installed.babric = JarConverter.detect(entries) == JarConverter.Kind.BABRIC;
		byte[] marker = entries.get(Upstream.MARKER);
		installed.marker = marker == null ? null : new String(marker, java.nio.charset.StandardCharsets.UTF_8);
		Registry.Entry known = registry.get(installed.hash);
		installed.ours = installed.babric || installed.marker != null || known != null
				&& (Registry.STATUS_OUTPUT.equals(known.status) || Registry.STATUS_OFFICIAL.equals(known.status));
		if (!found.containsKey(mod)) {
			found.put(mod, new ArrayList<Installed>());
		}
		found.get(mod).add(installed);
	}

	private void archive(Installed jar, Registry registry, Result result, java.util.Set<Path> handled, String why) {
		String name = jar.path.getFileName().toString();
		registry.put(jar.hash, new Registry.Entry(name, Registry.STATUS_REPLACED, null, System.currentTimeMillis()));
		String label = name + " (" + why + ")";
		result.converted++;
		result.convertedNames.add(label);
		handled.add(jar.path);
		planned.add(new Planned(jar.path, uniqueTarget(backupDir, name), null, null, new String[] { jar.hash }, label));
	}

	/** puts {@code build} where the jars in {@code replaced} were (or just adds it) */
	private void install(Upstream.Mod mod, Upstream.Build build, List<Installed> replaced, Registry registry,
			Result result, java.util.Set<Path> handled) throws IOException {
		String name = Upstream.outputName(mod, build.version);
		Path outPath = modsDir.resolve(name);
		boolean replacingItself = false;
		for (Installed jar : replaced) {
			replacingItself |= jar.path.equals(outPath);
		}
		if (!replacingItself) {
			outPath = uniqueTarget(modsDir, name);
		}
		Path tmpPath = modsDir.resolve(outPath.getFileName() + ".retroconvert.tmp");
		Files.write(tmpPath, build.jar);

		long now = System.currentTimeMillis();
		String outHash = Registry.sha256(build.jar);
		registry.put(outHash, new Registry.Entry(outPath.getFileName().toString(), Registry.STATUS_OUTPUT,
				Upstream.key(mod, build.version), now));

		// the jar occupying the target name moves out first
		List<Installed> order = new ArrayList<Installed>(replaced);
		for (int i = 0; i < order.size(); i++) {
			if (order.get(i).path.equals(outPath)) {
				order.add(0, order.remove(i));
			}
		}
		if (order.isEmpty()) {
			String label = name + " (installed)";
			result.converted++;
			result.convertedNames.add(label);
			planned.add(new Planned(null, null, tmpPath, outPath, new String[] { outHash }, label));
			return;
		}
		Installed first = order.remove(0);
		String oldName = first.path.getFileName().toString();
		registry.put(first.hash, new Registry.Entry(oldName, Registry.STATUS_REPLACED, name, now));
		String label = oldName + " -> " + outPath.getFileName();
		result.converted++;
		result.convertedNames.add(label);
		handled.add(first.path);
		planned.add(new Planned(first.path, uniqueTarget(backupDir, oldName), tmpPath, outPath,
				new String[] { first.hash, outHash }, label));
		for (Installed jar : order) {
			archive(jar, registry, result, handled, "superseded by " + outPath.getFileName());
		}
	}

	private static String modId(byte[] fabricModJson) {
		try {
			Object root = MiniJson.parse(new String(fabricModJson, java.nio.charset.StandardCharsets.UTF_8));
			if (root instanceof Map) {
				Object id = ((Map<?, ?>) root).get("id");
				return id == null ? null : String.valueOf(id);
			}
		} catch (RuntimeException malformed) {
			// fall through; the loader will complain about it, not us
		}
		return null;
	}

	/**
	 * forward: retrocommands-0.5.10-babric.jar -> retrocommands-0.5.10-ornithe.jar
	 * reverse: retrocommands-0.5.10-ornithe.jar -> retrocommands-0.5.10-babric.jar
	 */
	private static String outputName(String fileName, boolean reverse) {
		String stem = fileName.substring(0, fileName.length() - ".jar".length());
		String from = reverse ? "-ornithe" : "-babric";
		String to = reverse ? "-babric" : "-ornithe";
		if (stem.endsWith(from)) {
			stem = stem.substring(0, stem.length() - from.length());
		}
		return stem + to + ".jar";
	}

	/** picks a name not taken on disk NOR by an already-staged swap */
	private Path uniqueTarget(Path dir, String name) {
		Path path = dir.resolve(name);
		int counter = 1;
		while (Files.exists(path) || plannedTargets.contains(path)) {
			String stem = name.endsWith(".jar") ? name.substring(0, name.length() - 4) : name;
			path = dir.resolve(stem + "_" + counter++ + ".jar");
		}
		plannedTargets.add(path);
		return path;
	}

	private void cleanStaleTemp() {
		if (!Files.isDirectory(modsDir)) {
			return;
		}
		try {
			DirectoryStream<Path> stream = Files.newDirectoryStream(modsDir, "*.retroconvert.tmp");
			try {
				for (Path path : stream) {
					Files.deleteIfExists(path);
				}
			} finally {
				stream.close();
			}
		} catch (IOException ignored) {
		}
	}
}

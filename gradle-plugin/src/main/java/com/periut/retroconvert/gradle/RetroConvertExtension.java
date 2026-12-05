package com.periut.retroconvert.gradle;

import com.periut.retroconvert.JarConverter;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.UncheckedIOException;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.FileCollection;

import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * The {@code retroconvert { }} project extension.
 *
 * <p>Besides configuration ({@link #setTargetIntermediary}), it exposes
 * {@link #localize(Object)} — a helper you wrap around a dependency notation so a
 * mod published under one intermediary can be consumed in a workspace using the
 * other. It resolves the artifact, detects its intermediary, and (only if needed)
 * converts it to the local one before handing it to {@code modImplementation},
 * {@code modRuntimeOnly}, {@code modCompileOnly}, etc.
 */
public class RetroConvertExtension {
	private final Project project;
	private String targetIntermediary;
	private final java.util.List<Object> bundleDependencies = new java.util.ArrayList<Object>();
	private boolean bundleRuntimeLibraries = true;

	public RetroConvertExtension(Project project) {
		this.project = project;
	}

	/**
	 * Adds a dependency to nest into the {@code -babric} jar, turning it into a
	 * self-contained babric bundle. Each notation is resolved, reverse-converted to
	 * babric, and JiJ'd under {@code META-INF/jars/}. Call once per dependency.
	 */
	public void bundle(Object notation) {
		bundleDependencies.add(notation);
	}

	public java.util.List<Object> getBundleDependencies() {
		return bundleDependencies;
	}

	/** Whether the bundle should also include runtime libraries the babric env lacks (joptsimple). Default true. */
	public boolean isBundleRuntimeLibraries() {
		return bundleRuntimeLibraries;
	}

	public void setBundleRuntimeLibraries(boolean bundleRuntimeLibraries) {
		this.bundleRuntimeLibraries = bundleRuntimeLibraries;
	}

	/** Force the local intermediary: {@code "babric"} or {@code "ornithe"}. */
	public void setTargetIntermediary(String targetIntermediary) {
		this.targetIntermediary = targetIntermediary;
	}

	/**
	 * The intermediary this workspace compiles against. Explicit setting wins;
	 * otherwise inferred from the loom flavour applied (babric-loom-extension =&gt;
	 * babric, anything else =&gt; ornithe gen2).
	 */
	public String getTargetIntermediary() {
		if (targetIntermediary != null) {
			return targetIntermediary;
		}
		if (project.getPlugins().hasPlugin("babric-loom-extension")) {
			return "babric";
		}
		return "ornithe";
	}

	/**
	 * Resolves {@code notation} (any Gradle dependency notation), converts the jar
	 * to the local {@linkplain #getTargetIntermediary() target intermediary} if it
	 * isn't already, and returns it as a {@link FileCollection} ready to feed to a
	 * {@code mod*} configuration.
	 *
	 * <p>The collection holds everything the dev runtime needs to run that one mod:
	 * <ul>
	 *   <li>the converted jar;</li>
	 *   <li>every jar nested under {@code META-INF/jars/} (recursively): nested mods,
	 *       because Loom only explodes JiJ for maven-coordinate dependencies, and nested
	 *       plain libraries, because in production fabric-loader puts those on the
	 *       classpath too;</li>
	 *   <li>for a babric jar going to ornithe, the libraries the babric environment
	 *       provides and an ornithe one does not (see {@link #setEnvironmentLibraries}).</li>
	 * </ul>
	 * When both carry the same library, the nested one wins.
	 *
	 * <p>The pom's transitive dependencies are deliberately not added: as plain files
	 * they bypass Gradle's version conflict resolution and put a second copy of things
	 * the loader already provides (ASM, Mixin) on the classpath, which fabric-loader
	 * refuses to start with. Declare any you need as ordinary dependencies.
	 */
	public FileCollection localize(Object notation) {
		Configuration cfg = project.getConfigurations()
				.detachedConfiguration(project.getDependencies().create(notation));
		cfg.setTransitive(false);
		Set<File> files = cfg.resolve();
		if (files.size() != 1) {
			throw new GradleException("retroconvert.localize expected exactly one artifact for '"
					+ notation + "', but resolved " + files.size());
		}
		File src = files.iterator().next();
		String target = getTargetIntermediary();
		boolean babricTarget = "babric".equalsIgnoreCase(target);
		JarConverter.Kind want = babricTarget ? JarConverter.Kind.BABRIC : JarConverter.Kind.ORNITHE;

		// Cache key from the resolved artifact's immutable identity (path/size/mtime) plus
		// the target. Resolved module-cache files never change in place, so this lets a
		// repeat build skip the read + ASM rewrite entirely and just reuse the output.
		// The trailing layout tag changes whenever what gets extracted changes, so an
		// output cached by an older plugin is not mistaken for a complete one.
		String tag = shortHash(src.getAbsolutePath() + "|" + src.length() + "|"
				+ src.lastModified() + "|" + target + "|" + CACHE_LAYOUT);
		String name = src.getName();
		String base = name.endsWith(".jar") ? name.substring(0, name.length() - 4) : name;
		// Kept in the Gradle user home (not under build/) so it survives `clean` and is
		// shared across projects; the tag keys on the source's absolute path so there
		// are no cross-artifact collisions.
		File outDir = new File(project.getGradle().getGradleUserHomeDir(), "caches/retroconvert/localized");
		File out = new File(outDir, base + "-" + target + "-" + tag + ".jar");
		File jijDir = new File(outDir, base + "-" + target + "-" + tag + "-jij");
		File kindFile = new File(outDir, base + "-" + target + "-" + tag + ".kind");

		JarConverter.Kind sourceKind;
		if (out.isFile() && jijDir.isDirectory() && kindFile.isFile()) {
			project.getLogger().info("retroconvert: localize cache hit for {} -> {}", name, out.getName());
			sourceKind = readKind(kindFile);
		} else {
			sourceKind = convertAndExtract(src, name, target, want, babricTarget, outDir, out, jijDir, kindFile);
		}

		java.util.Map<String, File> byKey = new java.util.LinkedHashMap<String, File>();
		java.util.List<File> result = new java.util.ArrayList<File>();
		result.add(out);
		for (File nested : sortedJars(jijDir)) {
			addLibrary(byKey, nested);
		}
		if (environmentLibraries && sourceKind == JarConverter.Kind.BABRIC && !babricTarget) {
			for (String lib : BABRIC_ENVIRONMENT_LIBRARIES) {
				for (File f : resolveLenient(lib)) {
					addLibrary(byKey, f);
				}
			}
		}
		result.addAll(byKey.values());
		return project.files(result);
	}

	/** Bumped whenever {@link #convertAndExtract} starts writing something new. */
	private static final String CACHE_LAYOUT = "libs-v2";

	/**
	 * Libraries a babric dev/production environment puts on the classpath that an
	 * ornithe one does not, so a babric mod localized to ornithe gets them back.
	 * Babric ships Guava 33 and a current commons-lang3, where an ornithe runtime only
	 * has older ones: StationAPI, for one, calls {@code Suppliers.memoize} as a
	 * {@code java.util.function.Supplier} and {@code Validate.inclusiveBetween(long, ...)},
	 * and fails at startup and at texture load without them. These are the versions the
	 * official ornithe StationAPI build nests.
	 */
	private static final String[] BABRIC_ENVIRONMENT_LIBRARIES = {
			"com.google.guava:guava:33.5.0-jre",
			"com.google.guava:failureaccess:1.0.3",
			"org.apache.commons:commons-lang3:3.17.0",
	};

	private boolean environmentLibraries = true;

	public boolean isEnvironmentLibraries() {
		return environmentLibraries;
	}

	/**
	 * Whether {@link #localize} adds the babric environment's libraries (Guava 33, commons-lang3) when
	 * it converts a babric jar for an ornithe workspace. Default true.
	 */
	public void setEnvironmentLibraries(boolean environmentLibraries) {
		this.environmentLibraries = environmentLibraries;
	}

	private JarConverter.Kind convertAndExtract(File src, String name, String target, JarConverter.Kind want,
			boolean babricTarget, File outDir, File out, File jijDir, File kindFile) {
		try {
			byte[] bytes = Files.readAllBytes(src.toPath());
			JarConverter.Kind kind = Conversions.detect(bytes);
			byte[] result;
			if (kind == want || kind == JarConverter.Kind.NEUTRAL) {
				// Already in the local intermediary (or carries no tokens at all): pass
				// through, but still cache a copy so future builds are a pure cache hit.
				result = bytes;
				project.getLogger().info("retroconvert: {} already {} (no conversion needed)", name, kind);
			} else {
				// babric target <- ornithe source needs the reverse direction; the
				// ornithe target <- babric source is the forward direction.
				result = Conversions.convert(bytes, babricTarget);
				project.getLogger().lifecycle("retroconvert: localized {} ({} -> {})", name, kind, target);
			}

			Files.createDirectories(outDir.toPath());
			// Explode into a temp sibling first, then move whole artifacts into place, so a
			// cancelled build (or a concurrent localize of the same key under --parallel)
			// never leaves half-written output that a later run would treat as a cache hit.
			File tmpDir = new File(outDir, jijDir.getName() + "." + System.nanoTime() + ".tmp");
			Files.createDirectories(tmpDir.toPath());
			int nested = extractNestedJars(result, tmpDir);
			try {
				Files.move(tmpDir.toPath(), jijDir.toPath());
			} catch (IOException raced) {
				// another build finished the same extraction first; theirs is equivalent
				deleteRecursively(tmpDir);
				if (!jijDir.isDirectory()) {
					throw raced;
				}
			}
			if (nested > 0) {
				project.getLogger().lifecycle("retroconvert: exploded {} nested jar(s) from {} for the dev runtime", nested, name);
			}

			writeAtomically(out, result);
			// Written last: its presence is what marks the whole entry complete.
			writeAtomically(kindFile, kind.name().getBytes(StandardCharsets.UTF_8));
			return kind;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void writeAtomically(File target, byte[] data) throws IOException {
		File tmp = new File(target.getParentFile(), target.getName() + "." + System.nanoTime() + ".tmp");
		Files.write(tmp.toPath(), data);
		Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
	}

	private static JarConverter.Kind readKind(File kindFile) {
		try {
			return JarConverter.Kind.valueOf(new String(Files.readAllBytes(kindFile.toPath()), StandardCharsets.UTF_8).trim());
		} catch (IOException | IllegalArgumentException e) {
			return JarConverter.Kind.NEUTRAL;
		}
	}

	private Set<File> resolveLenient(Object notation) {
		Configuration cfg = project.getConfigurations()
				.detachedConfiguration(project.getDependencies().create(notation));
		cfg.setTransitive(false);
		org.gradle.api.artifacts.ArtifactCollection artifacts = cfg.getIncoming()
				.artifactView(view -> view.setLenient(true)).getArtifacts();
		Set<File> files = new java.util.LinkedHashSet<File>();
		for (org.gradle.api.artifacts.result.ResolvedArtifactResult a : artifacts.getArtifacts()) {
			files.add(a.getFile());
		}
		for (Throwable failure : artifacts.getFailures()) {
			project.getLogger().warn("retroconvert: could not resolve a dependency of {}: {} "
					+ "(add its repository if the dev runtime is missing classes)", notation, failure.getMessage());
		}
		return files;
	}

	/** Keeps the first jar seen for each library ({@code group:artifact}, else file name). */
	private static void addLibrary(java.util.Map<String, File> byKey, File jar) {
		String key = libraryKey(jar);
		if (!byKey.containsKey(key)) {
			byKey.put(key, jar);
		}
	}

	/**
	 * A version-free identity for a jar: the fabric mod id, else the maven
	 * {@code groupId:artifactId} from {@code META-INF/maven/../pom.properties}, else
	 * the file name with any trailing version stripped.
	 */
	private static String libraryKey(File jar) {
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar)) {
			java.util.zip.ZipEntry fmj = zip.getEntry("fabric.mod.json");
			if (fmj != null) {
				String json = new String(zip.getInputStream(fmj).readAllBytes(), StandardCharsets.UTF_8);
				java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
				if (m.find()) {
					return "mod:" + m.group(1);
				}
			}
			java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
			while (entries.hasMoreElements()) {
				java.util.zip.ZipEntry e = entries.nextElement();
				String n = e.getName();
				if (n.startsWith("META-INF/maven/") && n.endsWith("/pom.properties")) {
					java.util.Properties props = new java.util.Properties();
					props.load(zip.getInputStream(e));
					String g = props.getProperty("groupId");
					String a = props.getProperty("artifactId");
					if (g != null && a != null) {
						return g + ":" + a;
					}
				}
			}
		} catch (IOException ignored) {
			// fall through to the file name
		}
		return jar.getName().replaceFirst("-\\d[^/]*\\.jar$", "").replaceFirst("\\.jar$", "");
	}

	private static java.util.List<File> sortedJars(File dir) {
		File[] nested = dir.listFiles((d, n) -> n.endsWith(".jar"));
		if (nested == null) {
			return java.util.Collections.emptyList();
		}
		java.util.Arrays.sort(nested);
		return java.util.Arrays.asList(nested);
	}

	/**
	 * Writes every nested {@code META-INF/jars/*.jar} into {@code dir}, recursing for
	 * deeper nesting: mods so fabric-loader sees them in dev, plain libraries because
	 * the loader puts those on the production classpath as well. Returns the number of
	 * jars written.
	 */
	private int extractNestedJars(byte[] jarBytes, File dir) throws IOException {
		int written = 0;
		java.util.Map<String, byte[]> entries = JarConverter.readEntries(new java.io.ByteArrayInputStream(jarBytes));
		for (java.util.Map.Entry<String, byte[]> e : entries.entrySet()) {
			String entryName = e.getKey();
			byte[] data = e.getValue();
			if (data == null || !entryName.startsWith("META-INF/jars/") || !entryName.endsWith(".jar")) {
				continue;
			}
			try {
				JarConverter.readEntries(new java.io.ByteArrayInputStream(data));
			} catch (IOException unreadable) {
				continue; // not a readable jar; leave it to the loader in production
			}
			File f = new File(dir, entryName.substring(entryName.lastIndexOf('/') + 1));
			if (!f.isFile()) {
				Files.write(f.toPath(), data);
				written++;
			}
			written += extractNestedJars(data, dir);
		}
		return written;
	}

	private static void deleteRecursively(File file) throws IOException {
		File[] children = file.listFiles();
		if (children != null) {
			for (File child : children) {
				deleteRecursively(child);
			}
		}
		Files.deleteIfExists(file.toPath());
	}

	/** First 12 hex chars of the SHA-256 of {@code s} — a short, stable cache tag. */
	private static String shortHash(String s) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
			String hex = String.format("%064x", new BigInteger(1, digest));
			return hex.substring(0, 12);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e); // SHA-256 is guaranteed present
		}
	}
}

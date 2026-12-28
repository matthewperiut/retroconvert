package com.periut.retroconvert;

import static com.periut.retroconvert.TestJars.BABRIC_WORLD;
import static com.periut.retroconvert.TestJars.QUIET;
import static com.periut.retroconvert.TestJars.mod;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Discovery, checksums, cache, fallback and the mods-folder behaviour, all offline. */
class UpstreamTest {
	private static final String MISSING = "net/minecraft/class_999999";
	private static final Upstream.Mod API = Upstream.STATION_API;

	@TempDir
	Path dir;

	private final TestJars.Maven maven = new TestJars.Maven();

	private Upstream upstream() throws IOException {
		return new Upstream(dir.resolve("cache"), new JarConverter(TestJars.tokens()),
				Verifier.runtime(getClass().getClassLoader()), QUIET, maven);
	}

	private static String marker(byte[] jar) throws IOException {
		return new String(JarConverter.readEntries(new ByteArrayInputStream(jar)).get(Upstream.MARKER),
				StandardCharsets.UTF_8);
	}

	@Test
	void versionOrder() {
		assertTrue(Upstream.compare("2.0.0-alpha.6.5", "2.0.0-alpha.6.4") > 0);
		assertTrue(Upstream.compare("2.0.0-alpha.6.10", "2.0.0-alpha.6.9") > 0);
		assertTrue(Upstream.compare("2.0.0-alpha.6", "2.0.0-alpha.5.4") > 0);
		assertTrue(Upstream.compare("2.0.0", "2.0.0-beta.1") > 0);
		assertTrue(Upstream.compare("2.0.0-beta.1", "2.0.0-alpha.9") > 0);
		assertTrue(Upstream.compare("3.2.10", "3.2.9") > 0);
		assertTrue(!Upstream.isRelease("3.3.0+gen2") && !Upstream.isRelease("3.2.2+devonly"));
	}

	@Test
	void takesNewestBabricRelease() throws Exception {
		maven.publish(API, "1.10.0", mod("stationapi", "1.10.0", BABRIC_WORLD));
		maven.publish(API, "1.9.0", mod("stationapi", "1.9.0", BABRIC_WORLD));
		maven.publish(API, "2.0.0+gen2", mod("stationapi", "2.0.0+gen2", BABRIC_WORLD));
		Upstream.Build build = upstream().best(API, null, null, null);
		assertEquals("1.10.0", build.version);
		assertEquals("StationAPI 1.10.0 " + Upstream.PIPELINE, marker(build.jar));
	}

	@Test
	void releaseThatDoesNotFitIsNamedAndSkipped() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		maven.publish(API, "1.1.0", mod("stationapi", "1.1.0", MISSING));
		assertEquals("1.0.0", upstream().best(API, null, null, null).version);
		Path report = dir.resolve("cache/StationAPI-1.1.0-" + Upstream.PIPELINE + ".rejected.txt");
		assertTrue(new String(Files.readAllBytes(report), StandardCharsets.UTF_8).contains(MISSING));
		// and an installed 1.0.0 is left alone from then on
		assertNull(upstream().best(API, "1.0.0", Upstream.key(API, "1.0.0"), null));
	}

	@Test
	void checksumMismatchIsNotInstalled() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		String url = Upstream.MAVEN + "net/modificationstation/StationAPI/1.0.0/StationAPI-1.0.0.jar";
		maven.files.put(url, mod("stationapi", "6.6.6", BABRIC_WORLD));
		assertThrows(IOException.class, () -> upstream().best(API, null, null, null));
		assertTrue(Files.notExists(dir.resolve("cache/StationAPI-1.0.0.jar")));
	}

	@Test
	void worksOfflineOnceCached() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		byte[] online = upstream().best(API, null, null, null).jar;
		maven.down = true;
		assertArrayEquals(online, upstream().best(API, null, null, null).jar);
		assertNull(upstream().best(API, "1.0.0", Upstream.key(API, "1.0.0"), null));
	}

	@Test
	void damagedCacheIsFetchedAgain() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		upstream().best(API, null, null, null);
		Files.write(dir.resolve("cache/StationAPI-1.0.0.jar"), new byte[] { 1, 2, 3 });
		assertNotNull(upstream().best(API, null, null, null));
	}

	@Test
	void neverDowngrades() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		assertNull(upstream().best(API, "1.1.0", Upstream.key(API, "1.1.0"), null));
	}

	@Test
	void newerLocalJarWins() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		byte[] local = mod("stationapi", "1.5.0", BABRIC_WORLD);
		assertEquals("1.5.0", upstream().best(API, null, null, local).version);
	}

	@Test
	void ownReleaseJarIsCheckedWhenTheMavenIsUnreachable() throws Exception {
		maven.down = true;
		assertEquals("1.0.0", upstream().best(API, null, null, mod("stationapi", "1.0.0", BABRIC_WORLD)).version);
	}

	// ---------- through the mods folder ----------

	private Converter.Result launch() throws IOException {
		Converter converter = new Converter(dir.resolve("mods"), dir.resolve("config"), QUIET);
		converter.setUpstreamSources(maven, Verifier.runtime(getClass().getClassLoader()));
		return converter.run();
	}

	private Set<String> mods() throws IOException {
		Set<String> names = new TreeSet<>();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir.resolve("mods"))) {
			for (Path path : stream) {
				names.add(path.getFileName().toString());
			}
		}
		return names;
	}

	private void place(String name, byte[] jar) throws IOException {
		Files.createDirectories(dir.resolve("mods"));
		Files.write(dir.resolve("mods").resolve(name), jar);
	}

	private static Set<String> set(String... names) {
		return new TreeSet<>(java.util.Arrays.asList(names));
	}

	@Test
	void replacesBabricJarAndKeepsItCurrent() throws Exception {
		maven.publish(API, "1.1.0", mod("stationapi", "1.1.0", BABRIC_WORLD));
		place("StationAPI-1.0.0.jar", mod("stationapi", "1.0.0", BABRIC_WORLD));
		assertEquals(1, launch().converted);
		assertEquals(set("StationAPI-1.1.0-ornithe.jar"), mods());
		assertTrue(Files.exists(dir.resolve("config/originals/StationAPI-1.0.0.jar")));

		assertEquals(0, launch().converted);

		maven.publish(API, "1.2.0", mod("stationapi", "1.2.0", BABRIC_WORLD));
		assertEquals(1, launch().converted);
		assertEquals(set("StationAPI-1.2.0-ornithe.jar"), mods());

		maven.down = true;
		assertEquals(0, launch().converted);
		assertEquals(set("StationAPI-1.2.0-ornithe.jar"), mods());
	}

	@Test
	void newReleaseThatDoesNotFitKeepsTheLastWorkingOne() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		place("StationAPI-1.0.0.jar", mod("stationapi", "1.0.0", BABRIC_WORLD));
		launch();
		maven.publish(API, "1.1.0", mod("stationapi", "1.1.0", MISSING));
		assertEquals(0, launch().converted);
		assertEquals(set("StationAPI-1.0.0-ornithe.jar"), mods());
	}

	@Test
	void gcapiBringsGlassNetworking() throws Exception {
		maven.publish(Upstream.GCAPI, "3.2.5", mod("gcapi3", "3.2.5", BABRIC_WORLD));
		maven.publish(Upstream.GLASS_NETWORKING, "1.0.7", mod("glassnetworking", "1.0.7", BABRIC_WORLD));
		place("GlassConfigAPI-3.2.4.jar", mod("gcapi3", "3.2.4", BABRIC_WORLD));
		assertEquals(2, launch().converted);
		assertEquals(set("GlassConfigAPI-3.2.5-ornithe.jar", "glass-networking-1.0.7-ornithe.jar"), mods());
		assertEquals(0, launch().converted);
	}

	@Test
	void portDownloadedByAnOlderRetroConvertIsReplaced() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		byte[] port = mod("stationapi", "0.9.0+gen2", "net/minecraft/unmapped/C_64041439");
		place("StationAPI-port.jar", port);
		Registry registry = new Registry();
		registry.put(Registry.sha256(port),
				new Registry.Entry("StationAPI-port.jar", Registry.STATUS_OFFICIAL, null, 0));
		registry.save(dir.resolve("config/cache.json"));
		launch();
		assertEquals(set("StationAPI-1.0.0-ornithe.jar"), mods());
	}

	@Test
	void playersOwnOrnitheJarIsLeftAlone() throws Exception {
		maven.publish(API, "1.0.0", mod("stationapi", "1.0.0", BABRIC_WORLD));
		place("mine.jar", mod("stationapi", "0.9.0+gen2", "net/minecraft/unmapped/C_64041439"));
		place("StationAPI-1.0.0.jar", mod("stationapi", "1.0.0", BABRIC_WORLD));
		launch();
		assertEquals(set("mine.jar"), mods());
		assertEquals(0, maven.requests);
	}

	@Test
	void unreachableMavenStillConvertsThePlayersJar() throws Exception {
		maven.down = true;
		place("StationAPI-1.0.0.jar", mod("stationapi", "1.0.0", BABRIC_WORLD));
		assertEquals(1, launch().converted);
		assertEquals(set("StationAPI-1.0.0-ornithe.jar"), mods());
		Map<String, byte[]> entries = JarConverter.readEntries(
				Files.newInputStream(dir.resolve("mods/StationAPI-1.0.0-ornithe.jar")));
		assertNotNull(entries.get(Upstream.MARKER));
	}
}

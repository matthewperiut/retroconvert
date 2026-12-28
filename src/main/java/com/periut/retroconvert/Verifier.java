package com.periut.retroconvert;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Static link check of converted jars against the running platform: every class
 * and member the bytecode references must exist, and every mixin target,
 * injection point, shadow, accessor, access widener and entrypoint must resolve.
 *
 * <p>A problem found here is a launch crash (or a silently missing hook) that
 * would otherwise surface as a mixin stack trace naming nothing the player
 * understands.
 */
public final class Verifier {
	/** Everything outside the jars under test: the game, its libraries, the JDK. */
	public interface Platform {
		/** @return class bytes for an internal name, or null when absent */
		byte[] find(String internalName) throws IOException;
	}

	/** resources visible to a class loader (plus the JDK through the system loader) */
	public static Platform platform(final ClassLoader loader) {
		return new Platform() {
			@Override
			public byte[] find(String internalName) throws IOException {
				String resource = internalName + ".class";
				InputStream in = loader.getResourceAsStream(resource);
				if (in == null) {
					in = ClassLoader.getSystemResourceAsStream(resource);
				}
				if (in == null) {
					return null;
				}
				try {
					return Downloader.readAll(in);
				} finally {
					in.close();
				}
			}
		};
	}

	/**
	 * The platform inside a running game. Minecraft comes from a bundled index of
	 * the whole b1.7.3 game (both sides, names and signatures only) because a
	 * client lacks the server's classes and the reverse; libraries come from the
	 * class path.
	 */
	public static Platform runtime(ClassLoader loader) throws IOException {
		InputStream in = Verifier.class.getResourceAsStream(GAME_INDEX);
		if (in == null) {
			throw new IOException("bundled game index missing");
		}
		final Map<String, byte[]> game;
		try {
			game = JarConverter.readEntries(in);
		} finally {
			in.close();
		}
		final Platform libraries = platform(loader);
		return new Platform() {
			@Override
			public byte[] find(String internalName) throws IOException {
				return internalName.startsWith("net/minecraft/") ? game.get(internalName + ".class")
						: libraries.find(internalName);
			}
		};
	}

	static final String GAME_INDEX = "/retroconvert/game-b1.7.3.jar";

	public static final class Report {
		/** will crash or misbehave */
		public final Set<String> errors = new LinkedHashSet<String>();
		/** references to optional integrations and the like */
		public final Set<String> warnings = new LinkedHashSet<String>();

		public boolean ok() {
			return errors.isEmpty();
		}
	}

	private static final class Jar {
		final String name;
		final Map<String, byte[]> entries;

		Jar(String name, Map<String, byte[]> entries) {
			this.name = name;
			this.entries = entries;
		}
	}

	private final Platform platform;
	private final Report report = new Report();
	private final List<Jar> jars = new ArrayList<Jar>();
	/** classes of the jars under test; they shadow the platform, as on Knot */
	private final Map<String, byte[]> modBytes = new HashMap<String, byte[]>();
	private final Map<String, ClassNode> nodes = new HashMap<String, ClassNode>();
	/** members and interfaces mixins add to their targets */
	private final Map<String, List<ClassNode>> mixinsInto = new HashMap<String, List<ClassNode>>();

	private Verifier(Platform platform) {
		this.platform = platform;
	}

	/** @param jarsByName every jar that will be installed together (nested jars are found automatically) */
	public static Report verify(Map<String, byte[]> jarsByName, Platform platform) throws IOException {
		Verifier v = new Verifier(platform);
		for (Map.Entry<String, byte[]> e : jarsByName.entrySet()) {
			v.addJar(e.getKey(), e.getValue());
		}
		v.checkMixins(); // first: fills mixinsInto, which member resolution needs
		for (Jar jar : v.jars) {
			v.checkResources(jar);
			v.checkTokens(jar);
			for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
				if (e.getValue() != null && e.getKey().endsWith(".class") && !e.getKey().startsWith("META-INF/")) {
					v.checkClass(jar, e.getValue());
				}
			}
		}
		return v.report;
	}

	private void addJar(String name, byte[] data) throws IOException {
		Map<String, byte[]> entries = JarConverter.readEntries(new ByteArrayInputStream(data));
		jars.add(new Jar(name, entries));
		for (Map.Entry<String, byte[]> e : entries.entrySet()) {
			String entry = e.getKey();
			if (e.getValue() == null) {
				continue;
			}
			if (entry.endsWith(".class") && !entry.startsWith("META-INF/")) {
				modBytes.put(entry.substring(0, entry.length() - ".class".length()), e.getValue());
			} else if (entry.startsWith("META-INF/jars/") && entry.endsWith(".jar")) {
				addJar(entry.substring("META-INF/jars/".length()), e.getValue());
			}
		}
	}

	/**
	 * A babric name that survived conversion. A class path is certainly the game's;
	 * a bare method_N may just as well be the mod's own, so it only warns (a real
	 * game reference also fails the member and mixin checks).
	 */
	private void checkTokens(Jar jar) {
		for (Map.Entry<String, byte[]> e : jar.entries.entrySet()) {
			if (e.getValue() == null || e.getKey().endsWith(".jar")) {
				continue;
			}
			java.util.regex.Matcher m = BABRIC_TOKEN.matcher(new String(e.getValue(), StandardCharsets.ISO_8859_1));
			while (m.find()) {
				(m.group().startsWith("net/") ? report.errors : report.warnings)
						.add("unmapped babric name " + m.group() + " in " + jar.name + "!" + e.getKey());
			}
		}
	}

	private static final java.util.regex.Pattern BABRIC_TOKEN = java.util.regex.Pattern
			.compile("net/minecraft/class_\\d+|\\b(?:method|field)_\\d+\\b");

	// ---------- class lookup ----------

	private ClassNode node(String internalName) throws IOException {
		if (nodes.containsKey(internalName)) {
			return nodes.get(internalName);
		}
		byte[] data = modBytes.get(internalName);
		if (data == null) {
			data = platform.find(internalName);
		}
		ClassNode node = null;
		if (data != null) {
			node = new ClassNode();
			// method bodies are only needed to find injection points in the game;
			// keeping them for every mod and library class would cost hundreds of MB
			new ClassReader(data).accept(node, internalName.startsWith("net/minecraft/")
					? ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG : ClassReader.SKIP_CODE);
		}
		nodes.put(internalName, node);
		return node;
	}

	/** packages whose absence cannot be an optional integration */
	private static boolean mandatory(String internalName) {
		return internalName.startsWith("net/minecraft/") || internalName.startsWith("com/google/common/")
				|| internalName.startsWith("org/apache/commons/lang3/");
	}

	private boolean requireClass(String internalName, String where) throws IOException {
		while (internalName.startsWith("[")) {
			internalName = internalName.substring(1);
		}
		if (internalName.startsWith("L") && internalName.endsWith(";")) {
			internalName = internalName.substring(1, internalName.length() - 1);
		}
		if (internalName.length() <= 1 || node(internalName) != null) {
			return true;
		}
		(mandatory(internalName) ? report.errors : report.warnings)
				.add("missing class " + internalName + " (referenced by " + where + ")");
		return false;
	}

	private void requireType(Type type, String where) throws IOException {
		if (type.getSort() == Type.METHOD) {
			for (Type argument : type.getArgumentTypes()) {
				requireType(argument, where);
			}
			requireType(type.getReturnType(), where);
		} else {
			while (type.getSort() == Type.ARRAY) {
				type = type.getElementType();
			}
			if (type.getSort() == Type.OBJECT) {
				requireClass(type.getInternalName(), where);
			}
		}
	}

	/**
	 * @return TRUE found, FALSE definitely absent, null unknowable (an ancestor
	 *     is not available, so the member may well be inherited from it)
	 */
	private Boolean hasMember(String owner, String name, String desc, boolean field, Set<String> seen)
			throws IOException {
		if (!seen.add(owner)) {
			return Boolean.FALSE;
		}
		ClassNode node = node(owner);
		if (node == null) {
			return null;
		}
		List<ClassNode> declaring = new ArrayList<ClassNode>();
		declaring.add(node);
		if (mixinsInto.containsKey(owner)) {
			declaring.addAll(mixinsInto.get(owner));
		}
		Boolean result = Boolean.FALSE;
		for (ClassNode candidate : declaring) {
			if (field ? findField(candidate, name, desc) != null : findMethod(candidate, name, desc) != null) {
				return Boolean.TRUE;
			}
			List<String> parents = new ArrayList<String>(candidate.interfaces);
			// a mixin's own superclass is the target's superclass, already walked
			if (candidate.superName != null) {
				parents.add(candidate.superName);
			}
			for (String parent : parents) {
				Boolean inherited = hasMember(parent, name, desc, field, seen);
				if (inherited == Boolean.TRUE) {
					return inherited;
				}
				if (inherited == null) {
					result = null;
				}
			}
		}
		return result;
	}

	private static MethodNode findMethod(ClassNode node, String name, String desc) {
		for (MethodNode method : node.methods) {
			if (method.name.equals(name) && (desc == null || method.desc.equals(desc))) {
				return method;
			}
		}
		return null;
	}

	private static FieldNode findField(ClassNode node, String name, String desc) {
		for (FieldNode field : node.fields) {
			if (field.name.equals(name) && (desc == null || field.desc.equals(desc))) {
				return field;
			}
		}
		return null;
	}

	private void requireMember(String owner, String name, String desc, boolean field, String where)
			throws IOException {
		if (owner.startsWith("[") || owner.startsWith("java/") || owner.startsWith("javax/")
				|| !requireClass(owner, where)) {
			return;
		}
		if (hasMember(owner, name, desc, field, new java.util.HashSet<String>()) == Boolean.FALSE) {
			report.errors.add("missing " + (field ? "field " : "method ") + owner + "." + name
					+ (field ? ":" : "") + desc + " (referenced by " + where + ")");
		}
	}

	// ---------- bytecode ----------

	private void checkClass(Jar jar, byte[] data) throws IOException {
		ClassNode node = new ClassNode();
		new ClassReader(data).accept(node, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
		String where = jar.name + "!" + node.name;
		if (node.superName != null) {
			requireClass(node.superName, where);
		}
		for (String itf : node.interfaces) {
			requireClass(itf, where);
		}
		Set<String> declared = new java.util.HashSet<String>();
		for (FieldNode field : node.fields) {
			requireType(Type.getType(field.desc), where);
		}
		for (MethodNode method : node.methods) {
			requireType(Type.getMethodType(method.desc), where);
			if (!declared.add(method.name + method.desc)) {
				report.errors.add("duplicate method " + node.name + "." + method.name + method.desc
						+ " (broken upstream, or two names merged by the mapping) in " + jar.name);
			}
			String at = where + "." + method.name;
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof MethodInsnNode) {
					MethodInsnNode call = (MethodInsnNode) insn;
					requireMember(call.owner, call.name, call.desc, false, at);
				} else if (insn instanceof FieldInsnNode) {
					FieldInsnNode access = (FieldInsnNode) insn;
					requireMember(access.owner, access.name, access.desc, true, at);
				} else if (insn instanceof TypeInsnNode) {
					requireClass(((TypeInsnNode) insn).desc, at);
				} else if (insn instanceof MultiANewArrayInsnNode) {
					requireClass(((MultiANewArrayInsnNode) insn).desc, at);
				} else if (insn instanceof LdcInsnNode && ((LdcInsnNode) insn).cst instanceof Type) {
					requireType((Type) ((LdcInsnNode) insn).cst, at);
				} else if (insn instanceof InvokeDynamicInsnNode) {
					for (Object argument : ((InvokeDynamicInsnNode) insn).bsmArgs) {
						if (argument instanceof org.objectweb.asm.Handle) {
							org.objectweb.asm.Handle handle = (org.objectweb.asm.Handle) argument;
							requireMember(handle.getOwner(), handle.getName(), handle.getDesc(),
									handle.getTag() <= Opcodes.H_PUTSTATIC, at);
						} else if (argument instanceof Type) {
							requireType((Type) argument, at);
						}
					}
				}
			}
		}
		if (!mixinClasses.contains(node.name)) {
			checkAbstracts(node, where);
		}
	}

	/** a missed rename of an override shows up as an unimplemented abstract game method */
	private void checkAbstracts(ClassNode node, String where) throws IOException {
		if ((node.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) != 0) {
			return;
		}
		Map<String, String> required = new LinkedHashMap<String, String>();
		Set<String> implemented = new java.util.HashSet<String>();
		List<String> queue = new ArrayList<String>();
		queue.add(node.name);
		for (int i = 0; i < queue.size(); i++) {
			ClassNode current = node(queue.get(i));
			if (current == null) {
				return; // unknowable
			}
			List<ClassNode> declaring = new ArrayList<ClassNode>();
			declaring.add(current);
			if (mixinsInto.containsKey(current.name)) {
				declaring.addAll(mixinsInto.get(current.name));
			}
			for (ClassNode candidate : declaring) {
				for (MethodNode method : candidate.methods) {
					if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) != 0) {
						continue;
					}
					// whatever a mixin declares exists on the target once applied, including
					// abstract @Accessor/@Invoker methods, which Mixin implements
					if ((method.access & Opcodes.ACC_ABSTRACT) == 0 || candidate != current) {
						implemented.add(method.name + method.desc);
					} else if (current.name.startsWith("net/minecraft/")) {
						required.put(method.name + method.desc, current.name);
					}
				}
				queue.addAll(candidate.interfaces);
				if (candidate.superName != null) {
					queue.add(candidate.superName);
				}
			}
		}
		for (Map.Entry<String, String> method : required.entrySet()) {
			if (!implemented.contains(method.getKey())) {
				report.errors.add("unimplemented " + method.getValue() + "." + method.getKey() + " in " + where);
			}
		}
	}

	// ---------- mixins ----------

	private final Set<String> mixinClasses = new java.util.HashSet<String>();

	private static final class Mixin {
		ClassNode node;
		final List<String> targets = new ArrayList<String>();
		Map<?, ?> refmap;
		boolean required;
		String where;
	}

	private static Map<?, ?> json(byte[] data) {
		if (data == null) {
			return null;
		}
		Object parsed = MiniJson.parse(new String(data, StandardCharsets.UTF_8));
		return parsed instanceof Map ? (Map<?, ?>) parsed : null;
	}

	private static List<?> list(Object value) {
		return value instanceof List ? (List<?>) value : java.util.Collections.emptyList();
	}

	private void checkMixins() throws IOException {
		List<Mixin> mixins = new ArrayList<Mixin>();
		for (Jar jar : jars) {
			Map<?, ?> mod = json(jar.entries.get("fabric.mod.json"));
			if (mod == null) {
				continue;
			}
			for (Object declared : list(mod.get("mixins"))) {
				String configName = String.valueOf(declared instanceof Map ? ((Map<?, ?>) declared).get("config")
						: declared);
				Map<?, ?> config = json(jar.entries.get(configName));
				if (config == null) {
					report.errors.add("missing mixin config " + configName + " in " + jar.name);
					continue;
				}
				collectMixins(jar, configName, config, mixins);
			}
		}
		for (Mixin mixin : mixins) {
			for (String target : mixin.targets) {
				if (!mixinsInto.containsKey(target)) {
					mixinsInto.put(target, new ArrayList<ClassNode>());
				}
				mixinsInto.get(target).add(mixin.node);
			}
		}
		for (Mixin mixin : mixins) {
			checkMixin(mixin);
		}
	}

	private void collectMixins(Jar jar, String configName, Map<?, ?> config, List<Mixin> out) throws IOException {
		String pkg = String.valueOf(config.get("package")).replace('.', '/');
		Map<?, ?> refmap = config.get("refmap") == null ? null
				: json(jar.entries.get(String.valueOf(config.get("refmap"))));
		Object injectors = config.get("injectors");
		boolean required = injectors instanceof Map
				&& ((Map<?, ?>) injectors).get("defaultRequire") instanceof Number
				&& ((Number) ((Map<?, ?>) injectors).get("defaultRequire")).intValue() > 0;
		for (String side : new String[] { "mixins", "client", "server" }) {
			for (Object name : list(config.get(side))) {
				String internal = pkg + "/" + String.valueOf(name).replace('.', '/');
				String where = jar.name + "!" + internal;
				ClassNode node = node(internal);
				if (node == null) {
					report.errors.add("missing mixin class " + internal + " listed in " + configName);
					continue;
				}
				mixinClasses.add(internal);
				Mixin mixin = new Mixin();
				mixin.node = node;
				mixin.where = where;
				mixin.required = required;
				mixin.refmap = refmap;
				AnnotationNode annotation = annotation(node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;");
				for (Object value : list(value(annotation, "value"))) {
					mixin.targets.add(((Type) value).getInternalName());
				}
				for (Object value : list(value(annotation, "targets"))) {
					mixin.targets.add(refmapped(mixin, String.valueOf(value)).replace('.', '/'));
				}
				out.add(mixin);
			}
		}
	}

	private static AnnotationNode annotation(List<AnnotationNode> annotations, String desc) {
		if (annotations != null) {
			for (AnnotationNode annotation : annotations) {
				if (annotation.desc.equals(desc)) {
					return annotation;
				}
			}
		}
		return null;
	}

	private static Object value(AnnotationNode annotation, String key) {
		if (annotation != null && annotation.values != null) {
			for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
				if (key.equals(annotation.values.get(i))) {
					return annotation.values.get(i + 1);
				}
			}
		}
		return null;
	}

	private static String refmapped(Mixin mixin, String reference) {
		if (mixin.refmap != null && mixin.refmap.get("mappings") instanceof Map) {
			Object forClass = ((Map<?, ?>) mixin.refmap.get("mappings")).get(mixin.node.name);
			if (forClass instanceof Map && ((Map<?, ?>) forClass).get(reference) != null) {
				return String.valueOf(((Map<?, ?>) forClass).get(reference));
			}
		}
		return reference;
	}

	/** "Lowner;name(args)ret", "Lowner;name:desc", "owner.name", "name*" — every part but the name optional */
	static String[] selector(String reference) {
		String text = reference.replaceAll("\\s", "");
		String owner = null;
		String desc = null;
		if (text.startsWith("L") && text.indexOf(';') > 0
				&& (text.indexOf('(') < 0 || text.indexOf(';') < text.indexOf('('))) {
			owner = text.substring(1, text.indexOf(';'));
			text = text.substring(text.indexOf(';') + 1);
		}
		int paren = text.indexOf('(');
		int colon = text.indexOf(':');
		if (paren >= 0) {
			desc = text.substring(paren);
			text = text.substring(0, paren);
		} else if (colon >= 0) {
			desc = text.substring(colon + 1);
			text = text.substring(0, colon);
		}
		int dot = text.lastIndexOf('.');
		if (dot >= 0) {
			owner = text.substring(0, dot).replace('.', '/');
			text = text.substring(dot + 1);
		}
		if (text.endsWith("*")) {
			text = text.substring(0, text.length() - 1);
		}
		return new String[] { owner, text.isEmpty() ? null : text, desc };
	}

	private void checkMixin(Mixin mixin) throws IOException {
		for (String target : mixin.targets) {
			ClassNode game = node(target);
			if (game == null) {
				(mandatory(target) ? report.errors : report.warnings)
						.add("mixin target class " + target + " does not exist (" + mixin.where + ")");
				continue;
			}
			for (FieldNode field : mixin.node.fields) {
				AnnotationNode shadow = annotation(field.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;");
				if (shadow != null && findField(game, shadowName(shadow, field.name), field.desc) == null) {
					report.errors.add("@Shadow field " + field.name + ":" + field.desc + " not in " + target + " ("
							+ mixin.where + ")");
				}
			}
			for (MethodNode method : mixin.node.methods) {
				for (AnnotationNode annotation : annotationsOf(method)) {
					checkMember(mixin, game, method, annotation);
				}
			}
		}
	}

	private static String shadowName(AnnotationNode shadow, String name) {
		Object prefix = value(shadow, "prefix");
		String text = prefix == null ? "shadow$" : String.valueOf(prefix);
		return name.startsWith(text) ? name.substring(text.length()) : name;
	}

	private static List<AnnotationNode> annotationsOf(MethodNode method) {
		List<AnnotationNode> all = new ArrayList<AnnotationNode>();
		if (method.visibleAnnotations != null) {
			all.addAll(method.visibleAnnotations);
		}
		if (method.invisibleAnnotations != null) {
			all.addAll(method.invisibleAnnotations);
		}
		return all;
	}

	private void checkMember(Mixin mixin, ClassNode game, MethodNode method, AnnotationNode annotation)
			throws IOException {
		String kind = annotation.desc.substring(annotation.desc.lastIndexOf('/') + 1,
				annotation.desc.length() - 1);
		String where = "@" + kind + " " + mixin.where + "." + method.name;
		if (kind.equals("Shadow") || kind.equals("Overwrite")) {
			String name = kind.equals("Shadow") ? shadowName(annotation, method.name) : method.name;
			if (findMethod(game, name, method.desc) == null) {
				report.errors.add(where + ": " + name + method.desc + " not in " + game.name);
			}
		} else if (kind.equals("Accessor") || kind.equals("Invoker")) {
			checkAccessor(mixin, game, method, annotation, kind.equals("Invoker"), where);
		} else if (value(annotation, "method") != null) {
			checkInjector(mixin, game, method, annotation, kind, where);
		}
	}

	private void checkAccessor(Mixin mixin, ClassNode game, MethodNode method, AnnotationNode annotation,
			boolean invoker, String where) throws IOException {
		Object explicit = value(annotation, "value");
		String name;
		String desc = null;
		if (explicit != null && !String.valueOf(explicit).isEmpty()) {
			String[] parts = selector(refmapped(mixin, String.valueOf(explicit)));
			name = parts[1];
			desc = parts[2];
		} else {
			name = method.name.replaceFirst("^.*\\$", "").replaceFirst("^(get|set|is|invoke|call|new|create)", "");
			// Mixin's rule: getXOffset means xOffset, but getTNT means TNT
			if (!name.isEmpty() && !name.equals(name.toUpperCase(java.util.Locale.ROOT))) {
				name = Character.toLowerCase(name.charAt(0)) + name.substring(1);
			}
			String[] parts = selector(refmapped(mixin, name));
			name = parts[1];
			desc = parts[2];
		}
		if (invoker) {
			if ("<init>".equals(name) || method.name.matches("^(new|create)[A-Z].*") && findMethod(game, name, null) == null) {
				name = "<init>";
				desc = Type.getMethodDescriptor(Type.VOID_TYPE, Type.getArgumentTypes(method.desc));
			}
			if (findMethod(game, name, desc != null ? desc : method.desc) == null) {
				report.errors.add(where + ": method " + name + method.desc + " not in " + game.name);
			}
		} else {
			Type[] arguments = Type.getArgumentTypes(method.desc);
			String type = arguments.length == 1 ? arguments[0].getDescriptor()
					: Type.getReturnType(method.desc).getDescriptor();
			if (findField(game, name, type) == null) {
				report.errors.add(where + ": field " + name + ":" + type + " not in " + game.name);
			}
		}
	}

	private void checkInjector(Mixin mixin, ClassNode game, MethodNode handler, AnnotationNode annotation,
			String kind, String where) throws IOException {
		Object require = value(annotation, "require");
		boolean required = require instanceof Integer ? (Integer) require > 0 : mixin.required;
		Set<String> problems = required ? report.errors : report.warnings;
		List<MethodNode> matched = new ArrayList<MethodNode>();
		for (Object reference : list(value(annotation, "method"))) {
			String[] parts = selector(refmapped(mixin, String.valueOf(reference)));
			boolean found = false;
			for (MethodNode candidate : game.methods) {
				if ((parts[1] == null || candidate.name.equals(parts[1]))
						&& (parts[2] == null || candidate.desc.equals(parts[2]))) {
					matched.add(candidate);
					found = true;
					if (parts[2] == null) {
						break; // a bare name selects the first match
					}
				}
			}
			if (!found) {
				problems.add(where + ": target method " + reference + " not in " + game.name);
			}
		}
		if (kind.equals("Inject")) {
			for (MethodNode target : matched) {
				checkInjectSignature(game, target, handler, where);
			}
		}
		if (matched.isEmpty()) {
			return;
		}
		Object at = value(annotation, "at");
		for (Object point : at instanceof List ? (List<?>) at : java.util.Arrays.asList(at)) {
			if (point instanceof AnnotationNode) {
				checkAt(mixin, matched, (AnnotationNode) point, problems, where);
			}
		}
		Object slice = value(annotation, "slice");
		for (Object part : slice instanceof List ? (List<?>) slice : java.util.Arrays.asList(slice)) {
			if (part instanceof AnnotationNode) {
				for (String end : new String[] { "from", "to" }) {
					Object point = value((AnnotationNode) part, end);
					if (point instanceof AnnotationNode) {
						checkAt(mixin, matched, (AnnotationNode) point, problems, where);
					}
				}
			}
		}
	}

	/** @Inject handlers take either just the callback info, or the target's arguments first */
	private void checkInjectSignature(ClassNode game, MethodNode target, MethodNode handler, String where) {
		Type[] given = Type.getArgumentTypes(handler.desc);
		int callback = -1;
		for (int i = 0; i < given.length; i++) {
			if (given[i].getSort() == Type.OBJECT && given[i].getInternalName()
					.startsWith("org/spongepowered/asm/mixin/injection/callback/CallbackInfo")) {
				callback = i;
				break;
			}
		}
		if (callback > 0) {
			Type[] wanted = Type.getArgumentTypes(target.desc);
			if (!Arrays.equals(wanted, Arrays.copyOf(given, callback))) {
				report.errors.add(where + ": handler arguments do not match " + game.name + "." + target.name
						+ target.desc);
			}
		}
	}

	private void checkAt(Mixin mixin, List<MethodNode> methods, AnnotationNode at, Set<String> problems,
			String where) {
		String value = String.valueOf(value(at, "value"));
		Object target = value(at, "target");
		if (target == null) {
			Object args = value(at, "args");
			for (Object arg : list(args)) {
				if (String.valueOf(arg).startsWith("class=")) {
					target = String.valueOf(arg).substring("class=".length());
				}
			}
		}
		boolean invoke = value.startsWith("INVOKE");
		boolean hasCode = false;
		for (MethodNode method : methods) {
			hasCode |= method.instructions.size() > 0;
		}
		if (!hasCode || target == null || !(invoke || value.equals("FIELD") || value.equals("NEW"))) {
			return;
		}
		String text = refmapped(mixin, String.valueOf(target));
		String[] parts = value.equals("NEW") ? null : selector(text);
		Object ordinal = value(at, "ordinal");
		int wanted = ordinal instanceof Integer && (Integer) ordinal > 0 ? (Integer) ordinal + 1 : 1;
		int best = 0;
		for (MethodNode method : methods) {
			int count = 0;
			for (AbstractInsnNode insn : method.instructions) {
				if (parts == null) {
					if (insn.getOpcode() == Opcodes.NEW) {
						String created = ((TypeInsnNode) insn).desc;
						String named = text.startsWith("(") ? text.substring(text.indexOf(')') + 1) : text;
						if (named.startsWith("L") && named.endsWith(";")) {
							named = named.substring(1, named.length() - 1);
						}
						count += created.equals(named.replace('.', '/')) ? 1 : 0;
					}
				} else if (invoke && insn instanceof MethodInsnNode) {
					MethodInsnNode call = (MethodInsnNode) insn;
					count += matches(parts, call.owner, call.name, call.desc) ? 1 : 0;
				} else if (!invoke && insn instanceof FieldInsnNode) {
					FieldInsnNode access = (FieldInsnNode) insn;
					count += matches(parts, access.owner, access.name, access.desc) ? 1 : 0;
				}
			}
			best = Math.max(best, count);
		}
		if (best < wanted) {
			problems.add(where + ": @At " + value + " " + text + (ordinal == null ? "" : " ordinal " + ordinal)
					+ " not found (" + best + " matching instruction(s))");
		}
	}

	private static boolean matches(String[] selector, String owner, String name, String desc) {
		return (selector[0] == null || selector[0].equals(owner)) && (selector[1] == null || selector[1].equals(name))
				&& (selector[2] == null || selector[2].equals(desc));
	}

	// ---------- access wideners, entrypoints ----------

	private void checkResources(Jar jar) throws IOException {
		Map<?, ?> mod = json(jar.entries.get("fabric.mod.json"));
		if (mod == null) {
			return;
		}
		if (mod.get("entrypoints") instanceof Map) {
			for (Object group : ((Map<?, ?>) mod.get("entrypoints")).values()) {
				for (Object entry : list(group)) {
					Object name = entry instanceof Map ? ((Map<?, ?>) entry).get("value") : entry;
					String cls = String.valueOf(name).split("::")[0].replace('.', '/');
					if (node(cls) == null) {
						report.errors.add("missing entrypoint class " + cls + " in " + jar.name);
					}
				}
			}
		}
		Object widener = mod.get("accessWidener");
		if (widener == null) {
			return;
		}
		byte[] data = jar.entries.get(String.valueOf(widener));
		if (data == null) {
			report.errors.add("missing access widener " + widener + " in " + jar.name);
			return;
		}
		for (String line : new String(data, StandardCharsets.UTF_8).split("\n")) {
			String[] parts = line.replaceAll("#.*", "").trim().split("\\s+");
			if (parts.length < 3) {
				continue;
			}
			String where = "access widener " + jar.name + "!" + widener;
			if (parts[1].equals("class")) {
				requireClass(parts[2], where);
			} else if (parts.length == 5 && requireClass(parts[2], where)) {
				ClassNode owner = node(parts[2]);
				boolean found = parts[1].equals("field") ? findField(owner, parts[3], parts[4]) != null
						: findMethod(owner, parts[3], parts[4]) != null;
				if (!found) {
					report.errors.add(where + ": " + parts[1] + " " + parts[2] + "." + parts[3] + " " + parts[4]
							+ " not found");
				}
			}
		}
	}
}

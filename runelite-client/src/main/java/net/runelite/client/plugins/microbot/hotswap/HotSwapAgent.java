package net.runelite.client.plugins.microbot.hotswap;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Development hot reload for the client's own code. Start the client with
 * {@code -javaagent:<client jar>=<classes dir>}; after {@code gradlew :client:compileJava} the changed
 * classes are swapped into the running client, so a script tick picks up the new code without a restart.
 * <p>
 * A stock JVM can only replace method bodies. Adding or removing methods, fields or lambdas needs
 * JetBrains Runtime started with {@code -XX:+AllowEnhancedClassRedefinition}, or a restart.
 * Classes that are new or not loaded yet are defined from the classes dir, so they win over the jar copy.
 * Static initialisers don't run again: a static field added by a reload starts out null/0, so create
 * such fields lazily rather than with an initialiser.
 */
public final class HotSwapAgent
{
	private static final String DEFAULT_CLASSES_DIR = "runelite-client/build/classes/java/main";
	private static final long POLL_MS = 1000;
	/** Gradle writes classes over a few seconds; reload once the output has stopped changing. */
	private static final long QUIET_MS = 1500;
	/** {@code LoggerFactory.SUCCESSFUL_INITIALIZATION} in slf4j 1.7 and 2.x. */
	private static final int SLF4J_SUCCESSFUL_INITIALIZATION = 3;

	// Not a static field: premain runs before RuneLite starts; see awaitLoggingReady
	private Logger log;

	private final Instrumentation instrumentation;
	private final Path classesDir;
	private final Map<Path, Long> modified = new HashMap<>();
	private final Map<Path, String> hashes = new HashMap<>();

	private HotSwapAgent(Instrumentation instrumentation, Path classesDir)
	{
		this.instrumentation = instrumentation;
		this.classesDir = classesDir;
	}

	public static void premain(String args, Instrumentation instrumentation)
	{
		Path dir = Paths.get(args == null || args.isEmpty() ? DEFAULT_CLASSES_DIR : args).toAbsolutePath().normalize();
		if (!Files.isDirectory(dir))
		{
			System.err.println("[HotSwap] classes dir not found, hot reload disabled: " + dir);
			return;
		}
		Thread thread = new Thread(() -> new HotSwapAgent(instrumentation, dir).run(), "Microbot-HotSwap");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY);
		thread.start();
	}

	private void run()
	{
		try
		{
			snapshot();
			awaitLoggingReady();
			log = LoggerFactory.getLogger(HotSwapAgent.class);
			log.info("[HotSwap] watching {} ({} classes); structural changes {}", classesDir, hashes.size(),
				enhancedRedefinition() ? "supported" : "need a restart (method bodies only)");

			Map<Path, Long> pending = new LinkedHashMap<>();
			long lastChange = 0;
			while (!Thread.currentThread().isInterrupted())
			{
				Thread.sleep(POLL_MS);
				// Gradle deletes and rewrites files while we scan; one bad pass must not end the watcher
				try
				{
					Map<Path, Long> changed = findChanged();
					if (!changed.isEmpty())
					{
						pending.putAll(changed);
						lastChange = System.currentTimeMillis();
					}
					else if (!pending.isEmpty() && System.currentTimeMillis() - lastChange >= QUIET_MS)
					{
						reload(new ArrayList<>(pending.keySet()));
						pending.clear();
					}
				}
				catch (Exception e)
				{
					log.debug("[HotSwap] scan failed, retrying: {}", e.toString());
				}
			}
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
		}
		catch (Exception e)
		{
			System.err.println("[HotSwap] stopped: " + e);
		}
	}

	/**
	 * Waits until RuneLite has initialised slf4j. Touching slf4j while it initialises hands the main
	 * thread a SubstituteLogger, and RuneLite's cast of the root logger to logback's Logger then
	 * crashes startup. Only already-loaded classes are inspected, so this never starts initialisation.
	 */
	private void awaitLoggingReady() throws InterruptedException
	{
		long deadline = System.currentTimeMillis() + 120_000;
		while (System.currentTimeMillis() < deadline)
		{
			for (Class<?> clazz : instrumentation.getAllLoadedClasses())
			{
				if (clazz.getName().equals("org.slf4j.LoggerFactory"))
				{
					try
					{
						java.lang.reflect.Field state = clazz.getDeclaredField("INITIALIZATION_STATE");
						state.setAccessible(true);
						if (state.getInt(null) == SLF4J_SUCCESSFUL_INITIALIZATION)
						{
							return;
						}
					}
					catch (ReflectiveOperationException | RuntimeException e)
					{
						// Unknown slf4j layout: fall back to the deadline
					}
				}
			}
			Thread.sleep(POLL_MS);
		}
	}

	private void snapshot() throws IOException
	{
		for (Path file : listClasses())
		{
			try
			{
				modified.put(file, Files.getLastModifiedTime(file).toMillis());
				hashes.put(file, hash(Files.readAllBytes(file)));
			}
			catch (IOException e)
			{
				// Deleted while listing
			}
		}
	}

	private Map<Path, Long> findChanged() throws IOException
	{
		Map<Path, Long> changed = new LinkedHashMap<>();
		for (Path file : listClasses())
		{
			long time;
			try
			{
				time = Files.getLastModifiedTime(file).toMillis();
			}
			catch (IOException e)
			{
				// Deleted while listing; a rewrite shows up on the next pass
				continue;
			}
			Long previous = modified.put(file, time);
			if (previous == null || previous != time)
			{
				changed.put(file, time);
			}
		}
		return changed;
	}

	private List<Path> listClasses() throws IOException
	{
		try (Stream<Path> files = Files.walk(classesDir))
		{
			return files.filter(f -> f.toString().endsWith(".class")).collect(Collectors.toList());
		}
	}

	private void reload(List<Path> files)
	{
		// Incremental compiles rewrite dependents with identical bytes; only real changes are swapped
		Map<String, byte[]> changed = new LinkedHashMap<>();
		for (Path file : files)
		{
			try
			{
				byte[] bytes = Files.readAllBytes(file);
				String hash = hash(bytes);
				if (!hash.equals(hashes.put(file, hash)))
				{
					changed.put(className(file), bytes);
				}
			}
			catch (IOException e)
			{
				// Deleted between scans (Gradle removes stale classes)
				modified.remove(file);
				hashes.remove(file);
			}
		}
		if (changed.isEmpty())
		{
			return;
		}

		Map<String, List<Class<?>>> loaded = new HashMap<>();
		for (Class<?> clazz : instrumentation.getAllLoadedClasses())
		{
			loaded.computeIfAbsent(clazz.getName(), k -> new ArrayList<>()).add(clazz);
		}

		List<String> defined = defineUnloaded(changed, loaded);
		List<ClassDefinition> definitions = new ArrayList<>();
		for (Map.Entry<String, byte[]> entry : changed.entrySet())
		{
			if (!defined.contains(entry.getKey()))
			{
				for (Class<?> clazz : loaded.getOrDefault(entry.getKey(), List.of()))
				{
					definitions.add(new ClassDefinition(clazz, entry.getValue()));
				}
			}
		}

		List<String> failed = new ArrayList<>();
		try
		{
			instrumentation.redefineClasses(definitions.toArray(new ClassDefinition[0]));
		}
		catch (Throwable batchError)
		{
			// One unsupported change fails the whole batch: retry singly to swap what can be swapped
			for (ClassDefinition definition : definitions)
			{
				try
				{
					instrumentation.redefineClasses(definition);
				}
				catch (Throwable e)
				{
					failed.add(simpleName(definition.getDefinitionClass().getName()) + " (" + reason(e) + ")");
				}
			}
		}

		int swapped = definitions.size() - failed.size();
		log.info("[HotSwap] reloaded {} class(es), defined {} new: {}", swapped, defined.size(),
			changed.keySet().stream().map(HotSwapAgent::simpleName).distinct().limit(12).collect(Collectors.joining(", ")));
		if (!failed.isEmpty())
		{
			log.warn("[HotSwap] could not reload {} - restart the client to apply: {}", failed.size(), String.join("; ", failed));
		}
	}

	/**
	 * Defines changed classes that the client hasn't loaded yet (new files, new inner classes), in the
	 * class loader and package of an already-loaded neighbour. Retries let a new class whose new
	 * superclass is defined later in the same batch succeed.
	 */
	private static List<String> defineUnloaded(Map<String, byte[]> changed, Map<String, List<Class<?>>> loaded)
	{
		List<String> remaining = changed.keySet().stream()
			.filter(name -> !loaded.containsKey(name))
			.collect(Collectors.toList());
		List<String> defined = new ArrayList<>();
		for (int pass = 0; pass < 3 && !remaining.isEmpty(); pass++)
		{
			for (String name : new ArrayList<>(remaining))
			{
				Class<?> neighbour = findNeighbour(name, loaded);
				if (neighbour == null)
				{
					// Nothing from this package is loaded yet: the jar copy loads on first use
					remaining.remove(name);
					continue;
				}
				try
				{
					MethodHandles.privateLookupIn(neighbour, MethodHandles.lookup()).defineClass(changed.get(name));
					defined.add(name);
					remaining.remove(name);
				}
				catch (LinkageError e)
				{
					if (e.getMessage() != null && e.getMessage().contains("duplicate"))
					{
						// Loaded from the jar between the scan and now; it will be redefined next time
						remaining.remove(name);
					}
				}
				catch (Exception e)
				{
					remaining.remove(name);
				}
			}
		}
		return defined;
	}

	private static Class<?> findNeighbour(String name, Map<String, List<Class<?>>> loaded)
	{
		int dot = name.lastIndexOf('.');
		String pkg = dot < 0 ? "" : name.substring(0, dot + 1);
		for (Map.Entry<String, List<Class<?>>> entry : loaded.entrySet())
		{
			String other = entry.getKey();
			if (other.startsWith(pkg) && other.indexOf('.', pkg.length()) < 0)
			{
				for (Class<?> clazz : entry.getValue())
				{
					if (clazz.getClassLoader() == ClassLoader.getSystemClassLoader())
					{
						return clazz;
					}
				}
			}
		}
		return null;
	}

	private String className(Path file)
	{
		String relative = classesDir.relativize(file).toString();
		return relative.substring(0, relative.length() - ".class".length()).replace('\\', '.').replace('/', '.');
	}

	private static String simpleName(String className)
	{
		return className.substring(className.lastIndexOf('.') + 1);
	}

	private static String reason(Throwable e)
	{
		if (e instanceof UnsupportedOperationException)
		{
			return "added/removed a method, field or lambda";
		}
		return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
	}

	private static boolean enhancedRedefinition()
	{
		return java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
			.anyMatch(arg -> arg.equals("-XX:+AllowEnhancedClassRedefinition"));
	}

	private static String hash(byte[] bytes)
	{
		try
		{
			return Arrays.toString(MessageDigest.getInstance("SHA-1").digest(bytes));
		}
		catch (Exception e)
		{
			throw new IllegalStateException(e);
		}
	}
}

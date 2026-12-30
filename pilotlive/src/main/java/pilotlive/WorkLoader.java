package pilotlive;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The classes of one version of a mod, all read into memory at once. So the file isn't held open, which on Windows would keep it from
 * being replaced, and a file that changes later can't mix two versions.
 */
final class WorkLoader extends ClassLoader {
	static {
		registerAsParallelCapable();
	}

	private final Map<String, byte[]> files = new HashMap<>();

	WorkLoader(String name, byte[] jar) throws IOException {
		super(name, WorkLoader.class.getClassLoader());
		try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(jar))) {
			for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
				// The jar carries this fixed part too. The one that is running stays.
				if (!entry.isDirectory() && !entry.getName().startsWith("META-INF/") && !entry.getName().startsWith("pilotlive/")) {
					files.put(entry.getName(), in.readAllBytes());
				}
			}
		}
		if (files.isEmpty()) {
			throw new IOException("it is not a jar, or it is damaged");
		}
	}

	/** Its own classes come first. The game has those of the same name from the version it started with. */
	@Override
	protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
		byte[] bytes = files.get(name.replace('.', '/') + ".class");
		if (bytes == null) {
			return super.loadClass(name, resolve);
		}
		synchronized (getClassLoadingLock(name)) {
			Class<?> known = findLoadedClass(name);
			return known != null ? known : defineClass(name, bytes, 0, bytes.length, WorkLoader.class.getProtectionDomain());
		}
	}

	@Override
	public InputStream getResourceAsStream(String name) {
		byte[] bytes = files.get(name);
		return bytes == null ? super.getResourceAsStream(name) : new ByteArrayInputStream(bytes);
	}

	/** Has Java look through every class now and not in the middle of the work. */
	void verify() throws ClassNotFoundException {
		for (String file : files.keySet()) {
			if (file.endsWith(".class")) {
				// Asking for its methods makes Java check a class, without running any of it.
				Class.forName(file.substring(0, file.length() - 6).replace('/', '.'), false, this).getDeclaredMethods();
			}
		}
	}

	String text(String file) throws IOException {
		byte[] bytes = files.get(file);
		if (bytes == null) {
			throw new IOException(file + " is missing in it");
		}
		return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
	}
}

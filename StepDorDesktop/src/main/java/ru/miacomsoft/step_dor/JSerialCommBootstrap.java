package ru.miacomsoft.step_dor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.security.CodeSource;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Загружает правильную нативную DLL для jSerialComm ДО первого обращения к SerialPort.
 *
 * Решает две проблемы:
 *  1) Axiom JDK 26 сообщает os.arch=aarch64 → jSerialComm распаковывает ARM64 DLL на x86_64.
 *  2) %TEMP% и %USERPROFILE%\.jSerialComm могут быть недоступны для записи.
 *
 * Стратегия: определить реальную архитектуру ОС через переменные окружения Windows,
 * извлечь из JAR jSerialComm нужный бинарник, положить в доступную папку и задать
 * системное свойство jSerialComm.library.path.
 */
public final class JSerialCommBootstrap {

    private static final String JSC_VERSION = "2.11.0";
    private static volatile boolean initialized = false;
    private static volatile String loadedPath = null;
    private static volatile String lastError = null;

    private JSerialCommBootstrap() {}

    /** Вызывать в самом начале main() и в SerialPortTransport.connect(). Идемпотентно. */
    public static synchronized void init() {
        if (initialized) return;
        initialized = true;

        try {
            // 1. Уже стоит свойство — уважаем его
            String existing = System.getProperty("jSerialComm.library.path");
            if (existing != null && !existing.trim().isEmpty()) {
                File dll = new File(existing, "jSerialComm.dll");
                if (dll.isFile()) {
                    loadedPath = existing;
                    System.out.println("[JSC] Используем jSerialComm.library.path=" + existing);
                    return;
                }
            }

            // 2. Определяем реальную архитектуру ОС
            String arch = detectWindowsArch();
            String jarSubDir = switch (arch) {
                case "x86_64" -> "Windows/x86_64";
                case "aarch64" -> "Windows/aarch64";
                case "x86"     -> "Windows/x86";
                default        -> "Windows/x86_64";
            };
            System.out.println("[JSC] PROCESSOR_ARCHITECTURE→" + arch + ", ресурс: " + jarSubDir + "/jSerialComm.dll");

            // 3. Ищем JAR jSerialComm
            File jarFile = findJSerialCommJar();
            if (jarFile == null || !jarFile.isFile()) {
                throw new IllegalStateException(
                        "jSerialComm-*.jar не найден в classpath. " +
                                "Проверьте Maven-зависимость com.fazecast:jSerialComm:" + JSC_VERSION);
            }
            System.out.println("[JSC] JAR: " + jarFile.getAbsolutePath());

            // 4. Извлекаем DLL из JAR в доступную папку
            File targetDir = chooseWritableDir();
            if (targetDir == null) {
                throw new IllegalStateException(
                        "Нет доступной для записи папки для jSerialComm.dll " +
                                "(проверены LOCALAPPDATA, user.home, java.io.tmpdir).");
            }
            File targetDll = new File(targetDir, "jSerialComm.dll");

            byte[] dllBytes = extractFromJar(jarFile, jarSubDir + "/jSerialComm.dll");
            if (dllBytes == null || dllBytes.length == 0) {
                throw new IllegalStateException(
                        "В " + jarFile.getName() + " не найден ресурс " + jarSubDir + "/jSerialComm.dll");
            }

            // Если файл уже есть и совпадает по размеру — не перезаписываем (Temp не трогаем)
            if (!(targetDll.isFile() && targetDll.length() == dllBytes.length)) {
                try (FileOutputStream fos = new FileOutputStream(targetDll)) {
                    fos.write(dllBytes);
                }
            }

            // 5. Ставим свойства jSerialComm
            System.setProperty("jSerialComm.library.path", targetDir.getAbsolutePath());
            System.setProperty("jSerialComm.noLibraryCleanup", "true");
            // На всякий случай — в java.library.path тоже
            String libPath = System.getProperty("java.library.path", "");
            if (!libPath.contains(targetDir.getAbsolutePath())) {
                System.setProperty("java.library.path",
                        targetDir.getAbsolutePath() + File.pathSeparator + libPath);
            }

            loadedPath = targetDir.getAbsolutePath();
            System.out.println("[JSC] DLL подготовлена: " + targetDll.getAbsolutePath()
                    + " (" + dllBytes.length + " байт)");
        } catch (Throwable t) {
            lastError = t.getMessage();
            System.err.println("[JSC] Ошибка bootstrap: " + t);
        }
    }

    public static String getLoadedPath() { return loadedPath; }
    public static String getLastError()  { return lastError; }

    // ==================== Внутренние методы ====================

    /**
     * Реальная архитектура ОС Windows. JDK может врать (os.arch=aarch64),
     * поэтому читаем переменные окружения Windows.
     */
    private static String detectWindowsArch() {
        String env = System.getenv("PROCESSOR_ARCHITEW6432");
        if (env == null || env.isEmpty()) env = System.getenv("PROCESSOR_ARCHITECTURE");
        if (env != null) {
            env = env.toUpperCase(Locale.ROOT);
            if (env.contains("ARM64") || env.contains("AARCH64")) return "aarch64";
            if (env.contains("AMD64") || env.contains("X86_64"))  return "x86_64";
            if (env.equals("X86"))                                return "x86";
        }
        // Fallback: os.arch
        String osArch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (osArch.contains("aarch64") || osArch.contains("arm64")) return "aarch64";
        if (osArch.contains("amd64") || osArch.contains("x86_64"))  return "x86_64";
        return "x86_64";
    }

    private static File findJSerialCommJar() {
        // 1. Сначала ищем по classpath — без Class.forName (без инициализации SerialPort!)
        String cp = System.getProperty("java.class.path", "");
        for (String part : cp.split(File.pathSeparator)) {
            if (part.toLowerCase(Locale.ROOT).contains("jserialcomm")
                    && part.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                File f = new File(part);
                if (f.isFile()) return f;
            }
        }
        // 2. Fallback через ProtectionDomain, но с initialize=false
        try {
            Class<?> sp = Class.forName("com.fazecast.jSerialComm.SerialPort",
                    false, JSerialCommBootstrap.class.getClassLoader());
            CodeSource cs = sp.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                File f = new File(cs.getLocation().toURI());
                if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".jar")) return f;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Выбирает первую доступную для записи папку. */
    private static File chooseWritableDir() {
        String localAppData = System.getenv("LOCALAPPDATA");
        String userHome     = System.getProperty("user.home");
        String tmpDir       = System.getProperty("java.io.tmpdir");

        String[] candidates = {
                localAppData != null ? localAppData + File.separator + "StepDor" + File.separator + "jsc" + File.separator + JSC_VERSION : null,
                userHome     != null ? userHome     + File.separator + ".stepdor" + File.separator + "jsc" + File.separator + JSC_VERSION : null,
                tmpDir       != null ? tmpDir       + File.separator + "StepDor_jsc" + File.separator + JSC_VERSION : null
        };

        for (String c : candidates) {
            if (c == null) continue;
            File dir = new File(c);
            if (!dir.exists()) {
                if (!dir.mkdirs()) continue;
            }
            if (dir.isDirectory() && dir.canWrite()) {
                // Проверяем, что реально можно писать файл
                File probe = new File(dir, "probe.tmp");
                try (FileOutputStream fos = new FileOutputStream(probe)) {
                    fos.write(1);
                } catch (Exception e) {
                    continue;
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    probe.delete();
                }
                return dir;
            }
        }
        return null;
    }

    /** Извлекает ресурс из JAR. */
    private static byte[] extractFromJar(File jarFile, String entryName) throws Exception {
        try (JarFile jar = new JarFile(jarFile)) {
            JarEntry entry = jar.getJarEntry(entryName);
            if (entry == null) {
                // Попробуем регистронезависимый поиск
                var entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry e = entries.nextElement();
                    if (e.getName().equalsIgnoreCase(entryName)) {
                        entry = e;
                        break;
                    }
                }
            }
            if (entry == null) return null;
            try (InputStream in = jar.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }
}
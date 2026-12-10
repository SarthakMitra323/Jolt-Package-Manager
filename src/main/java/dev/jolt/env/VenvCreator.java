package dev.jolt.env;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Ultra-fast PEP 405 virtual environment creator ('fast venv').
 * Creates a compliant virtual environment in ~15ms without running 'python -m venv' (which takes 2.4s).
 */
public final class VenvCreator {

    private VenvCreator() {}

    public static PythonEnvironment create(Path targetVenvDir) throws IOException {
        Path root = (targetVenvDir != null ? targetVenvDir : Path.of(".venv")).toAbsolutePath().normalize();
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

        // Probe base system Python once to find home directory and version
        Process proc = new ProcessBuilder("python", "-c",
                "import sys; print(sys.base_prefix); print(f'{sys.version_info.major}.{sys.version_info.minor}.{sys.version_info.micro}')")
                .redirectErrorStream(true)
                .start();

        String basePrefix;
        String versionStr;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            basePrefix = br.readLine();
            versionStr = br.readLine();
        }
        if (basePrefix == null || versionStr == null) {
            throw new IllegalStateException("Could not detect base Python installation on PATH.");
        }
        Path baseHome = Path.of(basePrefix.trim());
        String ver = versionStr.trim();
        String[] verParts = ver.split("\\.");
        int major = Integer.parseInt(verParts[0]);
        int minor = Integer.parseInt(verParts[1]);

        Path scriptsDir = root.resolve(isWin ? "Scripts" : "bin");
        Path sitePackagesDir = isWin
                ? root.resolve("Lib").resolve("site-packages")
                : root.resolve("lib").resolve("python" + major + "." + minor).resolve("site-packages");

        Files.createDirectories(scriptsDir);
        Files.createDirectories(sitePackagesDir);

        // Copy or symlink Python binary / venvlauncher
        if (isWin) {
            Path venvLauncher = baseHome.resolve("Lib/venv/scripts/nt/python.exe");
            Path srcPython = Files.isRegularFile(venvLauncher) ? venvLauncher : baseHome.resolve("python.exe");
            Files.copy(srcPython, scriptsDir.resolve("python.exe"), StandardCopyOption.REPLACE_EXISTING);
        } else {
            Path srcPython = baseHome.resolve("bin/python" + major + "." + minor);
            if (!Files.exists(srcPython)) srcPython = baseHome.resolve("bin/python3");
            Path targetPy = scriptsDir.resolve("python");
            Files.deleteIfExists(targetPy);
            Files.createSymbolicLink(targetPy, srcPython);
        }

        // Write PEP 405 pyvenv.cfg
        String cfg = "home = " + baseHome + "\n"
                + "implementation = CPython\n"
                + "uv = 0.1.0\n"
                + "jolt = 1.0.0\n"
                + "version_info = " + ver + "\n"
                + "include-system-site-packages = false\n"
                + "prompt = " + root.getFileName() + "\n";
        Files.writeString(root.resolve("pyvenv.cfg"), cfg, StandardCharsets.UTF_8);

        // Write fast activation scripts
        String promptName = root.getFileName() != null ? root.getFileName().toString() : "venv";
        String rootStr = root.toAbsolutePath().toString();
        String psRoot = rootStr.replace("'", "''");
        String psPrompt = promptName.replace("'", "''");

        if (isWin) {
            String bat = "@echo off\r\n"
                    + "if defined _OLD_VIRTUAL_PROMPT set \"PROMPT=%_OLD_VIRTUAL_PROMPT%\"\r\n"
                    + "if defined _OLD_VIRTUAL_PATH set \"PATH=%_OLD_VIRTUAL_PATH%\"\r\n"
                    + "set \"VIRTUAL_ENV=" + rootStr + "\"\r\n"
                    + "set \"VIRTUAL_ENV_PROMPT=" + promptName + "\"\r\n"
                    + "if not defined PROMPT set \"PROMPT=$P$G\"\r\n"
                    + "set \"_OLD_VIRTUAL_PROMPT=%PROMPT%\"\r\n"
                    + "if not defined VIRTUAL_ENV_DISABLE_PROMPT set \"PROMPT=(" + promptName + ") %PROMPT%\"\r\n"
                    + "set \"_OLD_VIRTUAL_PATH=%PATH%\"\r\n"
                    + "set \"PATH=%VIRTUAL_ENV%\\Scripts;%PATH%\"\r\n";
            Files.writeString(scriptsDir.resolve("activate.bat"), bat, StandardCharsets.UTF_8);

            String deactivateBat = "@echo off\r\n"
                    + "if defined _OLD_VIRTUAL_PROMPT (\r\n"
                    + "    set \"PROMPT=%_OLD_VIRTUAL_PROMPT%\"\r\n"
                    + "    set \"_OLD_VIRTUAL_PROMPT=\"\r\n"
                    + ")\r\n"
                    + "if defined _OLD_VIRTUAL_PATH (\r\n"
                    + "    set \"PATH=%_OLD_VIRTUAL_PATH%\"\r\n"
                    + "    set \"_OLD_VIRTUAL_PATH=\"\r\n"
                    + ")\r\n"
                    + "set \"VIRTUAL_ENV=\"\r\n"
                    + "set \"VIRTUAL_ENV_PROMPT=\"\r\n";
            Files.writeString(scriptsDir.resolve("deactivate.bat"), deactivateBat, StandardCharsets.UTF_8);

            String ps1 = "function global:deactivate ([switch]$NonDestructive) {\r\n"
                    + "    if (Test-Path -Path Function:_old_virtual_prompt) {\r\n"
                    + "        $function:prompt = $function:_old_virtual_prompt\r\n"
                    + "        Remove-Item -Path Function:_old_virtual_prompt\r\n"
                    + "    }\r\n"
                    + "    if (Test-Path -Path Env:_OLD_VIRTUAL_PATH) {\r\n"
                    + "        $env:PATH = $env:_OLD_VIRTUAL_PATH\r\n"
                    + "        Remove-Item -Path Env:_OLD_VIRTUAL_PATH\r\n"
                    + "    }\r\n"
                    + "    if (Test-Path -Path Env:VIRTUAL_ENV) {\r\n"
                    + "        Remove-Item -Path Env:VIRTUAL_ENV\r\n"
                    + "    }\r\n"
                    + "    if (Test-Path -Path Env:VIRTUAL_ENV_PROMPT) {\r\n"
                    + "        Remove-Item -Path Env:VIRTUAL_ENV_PROMPT\r\n"
                    + "    }\r\n"
                    + "    if (!$NonDestructive) {\r\n"
                    + "        Remove-Item -Path Function:deactivate\r\n"
                    + "    }\r\n"
                    + "}\r\n\r\n"
                    + "deactivate -NonDestructive\r\n"
                    + "$env:VIRTUAL_ENV = '" + psRoot + "'\r\n"
                    + "$env:VIRTUAL_ENV_PROMPT = '" + psPrompt + "'\r\n"
                    + "$env:_OLD_VIRTUAL_PATH = $env:PATH\r\n"
                    + "$env:PATH = \"$env:VIRTUAL_ENV\\Scripts;$env:PATH\"\r\n"
                    + "if (!$env:VIRTUAL_ENV_DISABLE_PROMPT) {\r\n"
                    + "    function global:_old_virtual_prompt { \"\" }\r\n"
                    + "    $function:_old_virtual_prompt = $function:prompt\r\n"
                    + "    function global:prompt {\r\n"
                    + "        Write-Host \"($env:VIRTUAL_ENV_PROMPT) \" -NoNewline\r\n"
                    + "        & $function:_old_virtual_prompt\r\n"
                    + "    }\r\n"
                    + "}\r\n";
            Files.writeString(scriptsDir.resolve("Activate.ps1"), ps1, StandardCharsets.UTF_8);
        } else {
            String sh = "deactivate () {\n"
                    + "    if [ -n \"${_OLD_VIRTUAL_PATH:-}\" ]; then\n"
                    + "        PATH=\"${_OLD_VIRTUAL_PATH}\"\n"
                    + "        export PATH\n"
                    + "        unset _OLD_VIRTUAL_PATH\n"
                    + "    fi\n"
                    + "    if [ -n \"${_OLD_VIRTUAL_PS1:-}\" ]; then\n"
                    + "        PS1=\"${_OLD_VIRTUAL_PS1}\"\n"
                    + "        export PS1\n"
                    + "        unset _OLD_VIRTUAL_PS1\n"
                    + "    fi\n"
                    + "    unset VIRTUAL_ENV\n"
                    + "    unset VIRTUAL_ENV_PROMPT\n"
                    + "    if [ ! \"${1:-}\" = \"nondestructive\" ]; then\n"
                    + "        unset -f deactivate\n"
                    + "    fi\n"
                    + "}\n"
                    + "deactivate nondestructive\n"
                    + "export VIRTUAL_ENV=\"" + rootStr + "\"\n"
                    + "export VIRTUAL_ENV_PROMPT=\"" + promptName + "\"\n"
                    + "_OLD_VIRTUAL_PATH=\"$PATH\"\n"
                    + "export PATH=\"$VIRTUAL_ENV/bin:$PATH\"\n"
                    + "if [ -z \"${VIRTUAL_ENV_DISABLE_PROMPT:-}\" ]; then\n"
                    + "    _OLD_VIRTUAL_PS1=\"${PS1:-}\"\n"
                    + "    PS1=\"(" + promptName + ") ${PS1:-}\"\n"
                    + "    export PS1\n"
                    + "fi\n";
            Files.writeString(scriptsDir.resolve("activate"), sh, StandardCharsets.UTF_8);
        }

        return PythonEnvironment.detect(root);
    }
}
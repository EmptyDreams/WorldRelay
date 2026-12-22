package top.kmar.mc.worldreplay.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RsyncToolsTest {

    @TempDir
    Path temporary;

    private final BundledRsync.Executables bundled = new BundledRsync.Executables(
        Path.of("worldrelay-tools/rsync.exe"), Path.of("worldrelay-tools/ssh.exe"));

    private static Process exited(int code) throws InterruptedException {
        Process process = mock(Process.class);
        when(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(true);
        when(process.exitValue()).thenReturn(code);
        return process;
    }

    @Test
    void workingBundleDoesNotLaunchSystemSsh() throws Exception {
        executable(temporary.resolve("System32/OpenSSH"), "ssh.exe");
        var calls = new ArrayList<Path>();
        var success = exited(0);
        assertSame(bundled, RsyncTools.selectSsh(bundled, temporary.toString(), ssh -> {
            calls.add(ssh);
            return success;
        }));
        assertEquals(List.of(bundled.ssh()), calls);
    }

    /** Windows 缺失 DLL 入口点时，必须实际探测系统 SSH，保留原 rsync。 */
    @Test
    void missingEntryPointFallsBackOnlyToWorkingSystemSsh() throws Exception {
        Path system = executable(temporary.resolve("System32/OpenSSH"), "ssh.exe");
        var calls = new ArrayList<Path>();
        var broken = exited(0xC0000139);
        var success = exited(0);
        var tools = RsyncTools.selectSsh(bundled, temporary.toString(), ssh -> {
            calls.add(ssh);
            return ssh.equals(system) ? success : broken;
        });
        assertEquals(List.of(bundled.ssh(), system), calls);
        assertEquals(new BundledRsync.Executables(bundled.rsync(), system), tools);
    }

    @Test
    void failedLaunchAndBrokenSystemSshReportUnavailability() throws Exception {
        Path system = executable(temporary.resolve("System32/OpenSSH"), "ssh.exe");
        var broken = exited(1);
        assertThrows(RsyncTools.SshUnavailableException.class, () ->
            RsyncTools.selectSsh(bundled, temporary.toString(), ssh -> {
                if (ssh.equals(system)) return broken;
                throw new IOException("could not launch");
            }));
        verify(broken).exitValue();
    }

    @Test
    void missingOrInvalidWindowsRootNeverSearchesPath() throws Exception {
        var broken = exited(0xC0000135);
        for (String root : new String[]{null, "", "relative", "bad\0path", temporary.toString()}) {
            var calls = new ArrayList<Path>();
            assertThrows(RsyncTools.SshUnavailableException.class, () ->
                RsyncTools.selectSsh(bundled, root, ssh -> {
                    calls.add(ssh);
                    return broken;
                }));
            assertEquals(List.of(bundled.ssh()), calls);
        }
    }

    @Test
    void timedOutProbeIsTerminatedBeforeFallback() throws Exception {
        Path system = executable(temporary.resolve("System32/OpenSSH"), "ssh.exe");
        Process hung = mock(Process.class);
        when(hung.isAlive()).thenReturn(true);
        var success = exited(0);
        var tools = RsyncTools.selectSsh(bundled, temporary.toString(), ssh -> {
            if (ssh.equals(bundled.ssh())) return hung;
            verify(hung).destroyForcibly();
            return success;
        });
        assertEquals(system, tools.ssh());
    }

    @Test
    void interruptionStopsProbeWithoutFallbackAndRestoresInterrupt() throws Exception {
        executable(temporary.resolve("System32/OpenSSH"), "ssh.exe");
        Process process = mock(Process.class);
        when(process.waitFor(5, TimeUnit.SECONDS)).thenThrow(new InterruptedException());
        when(process.isAlive()).thenReturn(true);
        var calls = new ArrayList<Path>();
        try {
            var failure = assertThrows(IOException.class, () ->
                RsyncTools.selectSsh(bundled, temporary.toString(), ssh -> {
                    calls.add(ssh);
                    return process;
                }));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            //noinspection ResultOfMethodCallIgnored
            Thread.interrupted();
        }
        assertEquals(List.of(bundled.ssh()), calls);
        verify(process).destroyForcibly();
    }

    /** 验证自定义模式使用用户明确指定的 SSH，即使 rsync 同目录另有 SSH，也不能替换用户选择。 */
    @Test
    void customModeUsesIndependentlySelectedSsh() throws IOException {
        Path rsync = executable(temporary.resolve("custom"), "rsync.exe");
        executable(rsync.getParent(), "ssh.exe");
        Path otherSsh = executable(temporary.resolve("other"), "ssh.exe");

        var tools = RsyncTools.customExecutables(rsync.toString(), otherSsh.toString());

        assertEquals(rsync, tools.rsync());
        assertEquals(otherSsh, tools.ssh());
    }

    /** 验证自动查找能从不同的 PATH 目录中找到两个已安装工具，并支持中文和空格路径。 */
    @Test
    void autoModeFindsBothToolsOnPath() throws IOException {
        Path rsync = executable(temporary.resolve("custom"), "rsync");
        Path ssh = executable(temporary.resolve("中文 SSH 工具"), "ssh");

        var tools = RsyncTools.findInstalled(false, rsync.getParent() + File.pathSeparator + ssh.getParent());

        assertEquals(rsync, tools.rsync());
        assertEquals(ssh, tools.ssh());
    }

    /** 验证选择自定义工具时直接返回指定程序，不提取或改写内置工具，也不要求存在游戏目录。 */
    @Test
    void customToolsDoNotTriggerBundledExtraction() throws IOException {
        Path rsync = executable(temporary.resolve("custom"), "rsync.exe");
        Path ssh = executable(temporary.resolve("separate-ssh"), "ssh.exe");
        Path game = temporary.resolve("uncreated-game");
        byte[] original = Files.readAllBytes(rsync);

        var tools = RsyncTools.prepare(game, RsyncMode.CUSTOM, rsync.toString(), ssh.toString());

        assertEquals(new BundledRsync.Executables(rsync, ssh), tools);
        assertArrayEquals(original, Files.readAllBytes(rsync));
        assertFalse(Files.exists(game));
    }

    /** 验证缺失的程序或误填的目录被明确拒绝，不悄悄回退到内置 rsync。 */
    @Test
    void missingExecutableAndDirectoryAreRejected() throws IOException {
        Path ssh = executable(temporary.resolve("ssh"), "ssh.exe");
        for (Path path : new Path[]{temporary.resolve("missing-rsync.exe"), Files.createDirectory(temporary.resolve("directory"))}) {
            var error = assertThrows(RsyncTools.ValidationException.class,
                () -> RsyncTools.customExecutables(path.toString(), ssh.toString()));
            assertEquals("error.rsync_path_unavailable", error.errorKey());
        }
    }

    /** 验证自动模式忽略空 PATH 项、相对目录和无效路径，不搜索工作目录，也不回退到内置工具。 */
    @Test
    void unusablePathEntriesDoNotSelectTools() {
        String searchPath = File.pathSeparator + "relative-bin" + File.pathSeparator + "invalid\0directory";

        var error = assertThrows(RsyncTools.ValidationException.class,
            () -> RsyncTools.findInstalled(true, searchPath));

        assertEquals("error.rsync_not_found", error.errorKey());
    }

    /** 验证自动模式使用 Windows 的 exe 名称，并在缺少 SSH 时返回可区分的错误。 */
    @Test
    void autoModeRequiresSshAsWellAsRsync() throws IOException {
        Path rsync = executable(temporary.resolve("installed"), "rsync.exe");
        var error = assertThrows(RsyncTools.ValidationException.class,
            () -> RsyncTools.findInstalled(true, rsync.getParent().toString()));
        assertEquals("error.ssh_not_found", error.errorKey());

        Path ssh = executable(rsync.getParent(), "ssh.exe");
        assertEquals(new BundledRsync.Executables(rsync, ssh),
            RsyncTools.findInstalled(true, rsync.getParent().toString()));
    }

    /** 验证自定义 SSH 路径无效时明确失败，即使 rsync 同目录中存在可用的 SSH，也不能自动替代。 */
    @Test
    void invalidCustomSshDoesNotFallBackToSibling() throws IOException {
        Path rsync = executable(temporary.resolve("custom"), "rsync.exe");
        executable(rsync.getParent(), "ssh.exe");

        var error = assertThrows(RsyncTools.ValidationException.class,
            () -> RsyncTools.customExecutables(rsync.toString(), temporary.resolve("missing-ssh.exe").toString()));

        assertEquals("error.ssh_path_unavailable", error.errorKey());
    }

    private static Path executable(Path directory, String name) throws IOException {
        Files.createDirectories(directory);
        Path file = Files.writeString(directory.resolve(name), "placeholder");
        // 只检查路径选择，不执行测试文件；POSIX 平台需设置执行权限。
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }

}
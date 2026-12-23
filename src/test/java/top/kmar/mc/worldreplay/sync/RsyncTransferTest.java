package top.kmar.mc.worldreplay.sync;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.kmar.worldrelay.sync.RsyncCommand;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RsyncTransferTest {

    @TempDir
    Path root;

    /** 验证同步命令启用增量校验和删除同步，并正确处理带空格的路径及 IPv6 地址。 */
    @Test
    void uploadAndDownloadUseDeltaChecksumsDeletionAndExplicitSshWithSpaces() throws Exception {
        var tools = new BundledRsync.Executables(root.resolve("工具 目录/rsync.exe"), root.resolve("SSH 目录/ssh.exe"));
        var upload = RsyncCommand.create("2001:db8::1", 2222, "work", true);
        var push = RsyncTransfer.command(tools, upload, root.resolve("用户 O'Brien/ssh.conf"));
        assertTrue(push.contains("--no-whole-file"));
        assertTrue(push.contains("--checksum"));
        assertTrue(push.contains("--delete-delay"));
        assertTrue(push.contains("--info=progress2"));
        assertTrue(push.contains("--outbuf=N"));
        assertTrue(push.contains("--no-inc-recursive"));
        assertTrue(Collections.disjoint(upload.arguments(), List.of("--info=progress2", "--outbuf=N", "--no-inc-recursive")));
        assertFalse(push.contains("--inplace"));
        assertEquals("./", push.get(push.size() - 2));
        assertEquals("work@[2001:db8::1]:./", push.getLast());
        assertTrue(push.get(push.indexOf("-e") + 1).contains("SSH 目录/ssh.exe' -F '"));
        assertTrue(push.get(push.indexOf("-e") + 1).contains("用户 O''Brien/ssh.conf' -p 2222"));
        var pull = RsyncTransfer.command(tools, RsyncCommand.create("2001:db8::1", 2222, "work", false), root.resolve("ssh.conf"));
        assertTrue(pull.contains("--info=progress2"));
        assertTrue(pull.contains("--outbuf=N"));
        assertTrue(pull.contains("--no-inc-recursive"));
        assertTrue(pull.contains("--info=flist2"));
        assertEquals(2, Collections.frequency(pull, "--itemize-changes"));
        assertEquals(push.getLast(), pull.get(pull.size() - 2));
        assertEquals("./", pull.getLast());
    }

    /** 回车进度和超长的无关输出不会吞掉结尾的增量统计。 */
    @Test
    void readsProgressAndFinalStatsAfterLargeOutput() throws Exception {
        String output = "\r     32,768  25%    1.25MB/s    0:00:04  "
            + "\r     65,536  50%  512.00kB/s    ??:??:?? (xfr#1, ir-chk=7/8)\r\n"
            + "a".repeat(65536) + "\n"
            + "\r    131,072 100%  865KiB/s    0:00:00 (xfr#2, to-chk=0/8)\n"
            + "\r    131,072 123%  999MB/s    0:00:00\n"
            + "Literal data: 1,024 bytes\r\nMatched data: 130,048 bytes";
        var samples = new ArrayList<RsyncTransfer.Progress>();
        var result = RsyncTransfer.readOutput(new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)), samples::add);
        assertEquals(List.of(new RsyncTransfer.Progress(25, "1.25MB/s"),
            new RsyncTransfer.Progress(50, "512.00kB/s"), new RsyncTransfer.Progress(100, "865KiB/s")), samples);
        assertEquals(new RsyncTransfer.Result(1024, 130048), result);
    }

    @Test
    void publishesAnUnterminatedSampleWithoutWaitingForAnotherRead() throws Exception {
        var samples = new ArrayList<RsyncTransfer.Progress>();
        var first = new RsyncTransfer.Progress(25, "1,024B/s");
        var chunks = List.of("\r        4,096B  25%  1,024B/s    0:00:", "12  ", "\r\nLiteral data: 4,096 bytes");
        var input = new InputStream() {
            private int next;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte @NotNull [] target, int offset, int length) {
                if (next == 1) assertTrue(samples.isEmpty());
                if (next == 2) assertEquals(List.of(first), samples);
                if (next == chunks.size()) return -1;
                byte[] bytes = chunks.get(next++).getBytes(StandardCharsets.UTF_8);
                System.arraycopy(bytes, 0, target, offset, bytes.length);
                return bytes.length;
            }
        };
        assertEquals(new RsyncTransfer.Result(4096, 0), RsyncTransfer.readOutput(input, samples::add));
        assertEquals(List.of(first), samples);
    }

    @Test
    void countsCompletedDownloadItemsWhenRsyncDoesNotReportByteProgress() throws Exception {
        String output = """
            receiving file list ... 5 files to consider
            WORLDRELAY-ITEM .d          0
            WORLDRELAY-ITEM cd+++++++++ 0
            WORLDRELAY-ITEM >f+++++++++ 1048740
            WORLDRELAY-ITEM *deleting   0
            WORLDRELAY-ITEM cd+++++++++ 0
            WORLDRELAY-ITEM .f          0
            Literal data: 1,048,576 bytes
            Matched data: 0 bytes
            """;
        var samples = new ArrayList<RsyncTransfer.Progress>();
        var result = RsyncTransfer.readOutput(new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)), samples::add);
        assertEquals(List.of(20, 40, 60, 80, 100), samples.stream().map(RsyncTransfer.Progress::percent).toList());
        assertEquals(new RsyncTransfer.Result(1_048_576, 0), result);
    }

    /** 验证凭据输出隐藏私钥，并拒绝通过用户名或主机公钥注入命令参数。 */
    @Test
    void credentialsAreNotPrintedAndRemoteUserCannotContainOptions() {
        String privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nSECRET\n-----END OPENSSH PRIVATE KEY-----\n";
        assertFalse(new RsyncTransfer.Credentials(privateKey, "ssh-ed25519 AAAA").toString().contains("SECRET"));
        assertThrows(IllegalArgumentException.class, () -> RsyncCommand.create("files.example", 22, "-oProxyCommand=bad", true));
        assertThrows(IllegalArgumentException.class, () -> new RsyncTransfer.Credentials(privateKey, "ssh-ed25519 AAAA\nHost *"));
        var arguments = new ArrayList<>(RsyncCommand.create("files.example", 22, "work", true).arguments());
        arguments.addFirst("--files-from=private-data");
        assertThrows(IllegalArgumentException.class, () -> new RsyncCommand("files.example", 22, "work", arguments));
    }

}

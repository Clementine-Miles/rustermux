package com.termux.shared.termux.shell.command.environment;

import com.termux.shared.shell.command.ExecutionRequest;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

public class CommandPreparationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void preservesScriptOptionsAndEveryUserArgument() throws IOException {
        Path script = temp.newFile("tool 雪 'name'").toPath();
        Files.write(script, "#!  /usr/bin/env\t-S bash -x\nprintf test\n".getBytes(StandardCharsets.UTF_8));
        List<String> arguments = List.of("", "two words", "$HOME", "echo; id", "'雪'");
        List<String> command = CommandPreparation.prepareArguments(script, arguments, Path.of("/termux/bin"));
        assertEquals(List.of("/termux/bin/env", "-S bash -x", script.toString(),
            "", "two words", "$HOME", "echo; id", "'雪'"), command);
    }

    @Test
    public void acceptsRelativeExecutableUnderTheActualDirectory() throws IOException {
        Path directory = temp.newFolder("selected work directory").toPath();
        Path script = Files.createFile(directory.resolve("my script"));
        assertEquals(script, CommandPreparation.resolveExecutable(directory, "./my script", "/system/bin").normalize());
        assertThrows(IOException.class, () -> CommandPreparation.resolveExecutable(directory,
            "./missing", "/system/bin"));
        assertThrows(IOException.class, () -> CommandPreparation.resolveDirectory(directory, "absent", null));
    }

    @Test
    public void unknownBinaryIsNotPassedToTheShell() throws IOException {
        Path executable = temp.newFile("binary").toPath();
        Files.write(executable, new byte[]{9, 8, 0, 1, 2});
        assertEquals(List.of(executable.toString(), "arg"),
            CommandPreparation.prepareArguments(executable, List.of("arg"), Path.of("/termux/bin")));
    }

    @Test
    public void recoveryUsesExistingAndroidDirectoryWithoutCreatingThePackageHome() throws IOException {
        Path files = temp.getRoot().toPath();
        Path home = files.resolve("uninstalled-home");
        assertEquals(files, CommandPreparation.resolveDirectory(home, null, files));
        assertEquals(files, CommandPreparation.resolveDirectory(home, "unavailable", files));
        assertFalse(Files.exists(home));
    }

    @Test
    public void androidLaunchLeavesShebangResolutionToTheKernel() throws IOException {
        Path script = temp.newFile("native-script").toPath();
        Files.write(script, "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(script.toString(), "two words"),
            CommandPreparation.prepareArguments(script, List.of("two words"), null));
    }

    @Test
    public void requestCopiesInputsAndEnvironmentFileEscapesShellExpansion() {
        String[] arguments = {"original"};
        Map<String, String> variables = new HashMap<>(Map.of("VAR", "$HOME`cmd`\\\""));
        ExecutionRequest request = new ExecutionRequest(ExecutionRequest.Mode.BACKGROUND,
            "tool", arguments, null, variables);
        arguments[0] = "mutated";
        variables.put("VAR", "changed");
        assertEquals(List.of("original"), request.arguments);
        assertEquals("export VAR=\"\\$HOME\\`cmd\\`\\\\\\\"\"\n", CommandPreparation.dotenv(request.environment));
    }
}

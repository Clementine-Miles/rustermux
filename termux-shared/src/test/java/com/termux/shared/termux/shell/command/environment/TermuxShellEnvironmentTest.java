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
import static org.junit.Assert.assertThrows;

public class TermuxShellEnvironmentTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void preservesScriptOptionsAndEveryUserArgument() throws IOException {
        Path script = temp.newFile("tool 雪 'name'").toPath();
        Files.write(script, "#!  /usr/bin/env\t-S bash -x\nprintf test\n".getBytes(StandardCharsets.UTF_8));
        List<String> arguments = List.of("", "two words", "$HOME", "echo; id", "'雪'");
        List<String> command = TermuxShellEnvironment.prepareArguments(script, arguments, "/termux/bin");
        assertEquals(List.of("/termux/bin/env", "-S bash -x", script.toString(),
            "", "two words", "$HOME", "echo; id", "'雪'"), command);
    }

    @Test
    public void acceptsRelativeExecutableUnderTheActualDirectory() throws IOException {
        Path directory = temp.newFolder("selected work directory").toPath();
        Path script = Files.createFile(directory.resolve("my script"));
        assertEquals(script, TermuxShellEnvironment.resolveExecutable(directory, "./my script", "/system/bin").normalize());
        assertThrows(IOException.class, () -> TermuxShellEnvironment.resolveExecutable(directory,
            "./missing", "/system/bin"));
        assertThrows(IOException.class, () -> TermuxShellEnvironment.resolveDirectory(directory.resolve("absent").toString()));
    }

    @Test
    public void unknownBinaryIsNotPassedToTheShell() throws IOException {
        Path executable = temp.newFile("binary").toPath();
        Files.write(executable, new byte[]{9, 8, 0, 1, 2});
        assertEquals(List.of(executable.toString(), "arg"),
            TermuxShellEnvironment.prepareArguments(executable, List.of("arg"), "/termux/bin"));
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
        assertEquals("export VAR=\"\\$HOME\\`cmd\\`\\\\\\\"\"\n", TermuxShellEnvironment.dotenv(request.environment));
    }
}

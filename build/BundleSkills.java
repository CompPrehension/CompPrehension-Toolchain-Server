import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipInputStream;

/** Invoked by Maven before resources are copied. Only committed Git content enters the JAR. */
class BundleSkills {
    public static void main(String[] args) throws Exception {
        Path target = Path.of(args[0]).toAbsolutePath().normalize();
        Path generated = target.resolve("generated-resources/skills");
        deleteTree(generated);
        deleteTree(Path.of(args[1]).toAbsolutePath().normalize().resolve("skills"));
        if (Boolean.parseBoolean(args[2])) return;

        Path repositories = target.resolve("skill-repositories");
        Files.createDirectories(repositories);
        List<String> index = new ArrayList<>();
        for (int i = 3; i < args.length; i += 3) {
            String name = args[i];
            String url = args[i + 1];
            String revision = args[i + 2];
            if (!name.matches("[a-z0-9-]+") || !revision.matches("[0-9a-f]{40}")) {
                throw new IllegalArgumentException("Expected skill directory name and full commit SHA: " + name);
            }
            Path repo = repositories.resolve(name);
            if (!Files.exists(repo)) {
                git(repositories, "clone", "--no-checkout", "--depth", "1", "--no-tags", "--", url, name);
            }
            if (!git(repo, "remote", "get-url", "origin").equals(url)) {
                git(repo, "remote", "set-url", "origin", url);
            }
            if (!git(repo, "rev-parse", "HEAD").equals(revision)) {
                git(repo, "fetch", "--depth", "1", "origin", revision);
            }
            if (!git(repo, "rev-parse", "HEAD").equals(revision) || !Files.isRegularFile(repo.resolve("SKILL.md"))) {
                git(repo, "checkout", "--detach", "--force", revision);
            }
            if (!git(repo, "rev-parse", "HEAD").equals(revision)) {
                throw new IllegalStateException("Incorrect revision for " + name);
            }

            Path archive = repositories.resolve(name + ".zip");
            git(repo, "archive", "--format=zip", "--output=" + archive, revision);
            Path destination = generated.resolve(name);
            try (var zip = new ZipInputStream(Files.newInputStream(archive))) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (entry.isDirectory() || entry.getName().equals(".gitignore")) continue;
                    Path file = destination.resolve(entry.getName()).normalize();
                    if (!file.startsWith(destination)) throw new IOException("Invalid archive path: " + entry.getName());
                    Files.createDirectories(file.getParent());
                    Files.copy(zip, file);
                    index.add(name + "/" + entry.getName());
                }
            } finally {
                Files.deleteIfExists(archive);
            }
            if (!Files.isRegularFile(destination.resolve("SKILL.md"))) {
                throw new IOException("Missing SKILL.md in " + name);
            }
            System.out.println("Bundled " + name + " at " + revision);
        }
        index.sort(Comparator.naturalOrder());
        Files.write(generated.resolve("index.txt"), index, StandardCharsets.UTF_8);
    }

    private static String git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (process.waitFor() != 0) throw new IOException("Git failed: " + String.join(" ", args));
        return output;
    }

    private static void deleteTree(Path directory) throws IOException {
        if (!Files.exists(directory)) return;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}

package com.example.inventory.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** The example messages in contracts/, which the producers and the consumers of a topic are both tested against. */
public final class Contracts {

    /** Tests run in the module's folder. */
    private static final Path ROOT = Path.of("..", "..", "contracts");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Contracts() {
    }

    /** The names of a topic's examples, without the extension. */
    public static List<String> names(String topic) {
        try (Stream<Path> files = Files.list(existing(ROOT.resolve(topic)))) {
            return files.map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".json"))
                    .map(name -> name.substring(0, name.length() - ".json".length()))
                    .sorted()
                    .toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static String body(String topic, String name) {
        try {
            return Files.readString(existing(ROOT.resolve(topic).resolve(name + ".json")));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static ObjectNode json(String body) {
        try {
            JsonNode node = MAPPER.readTree(body);
            return (ObjectNode) node;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static Path existing(Path path) {
        if (!Files.exists(path)) {
            throw new IllegalStateException("No message contract at " + path.toAbsolutePath().normalize()
                    + ": the tests read the contracts/ folder at the repository root, relative to the module's folder");
        }
        return path;
    }
}

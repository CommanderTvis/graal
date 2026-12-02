package plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import lib.Task;

public class ReflectResource implements Task {
    @Override
    public String run() {
        try (InputStream in = Task.class.getResourceAsStream("data.txt")) {
            String viaClass = in == null ? "null" : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            boolean viaLoader = Task.class.getClassLoader().getResource("lib/data.txt") != null;
            int services = java.util.Collections.list(ClassLoader.getSystemClassLoader().getResources("META-INF/services/lib.Service")).size();
            return "resource " + viaClass + " " + viaLoader + " " + services;
        } catch (IOException e) {
            return e.toString();
        }
    }
}

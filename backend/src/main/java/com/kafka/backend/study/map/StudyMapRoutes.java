package com.kafka.backend.study.map;

public final class StudyMapRoutes {
    public static final String BASE = "/api/study/map";
    public static final String READ = "orbit:read:study-map";
    public static final String PROPOSE = "orbit:propose:study-map";

    private StudyMapRoutes() {}

    public static boolean delegated(String method, String path) {
        return ("GET".equals(method) && ((BASE + "/context").equals(path) || (BASE + "/search").equals(path)))
            || ("POST".equals(method) && (BASE + "/proposals").equals(path));
    }
}

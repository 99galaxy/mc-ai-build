package dev.mcagent;

import java.util.List;
import java.util.UUID;

record TaskView(UUID id, String prompt, String phase, int revision, String summary, String report,
                List<String> workers, int total, int remaining, int skipped, int calls,
                int tokens, List<String> history) {}

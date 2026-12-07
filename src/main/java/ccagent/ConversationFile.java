package ccagent;

import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.*;
import static java.nio.file.StandardCopyOption.*;

record ConversationFile(Path path) {
    AgentTurn.Conversation read() throws IOException {
        try (var reader = Files.newBufferedReader(path)) {
            var saved = OpenAI.JSON.fromJson(reader, AgentTurn.Conversation.class);
            if (saved == null || saved.client() == null || saved.history() == null)
                throw new JsonParseException("缺少对话记录");
            return saved;
        } catch (NoSuchFileException e) {
            return null;
        } catch (JsonParseException e) {
            throw new IOException("对话文件损坏：" + path.getFileName() + "。可从备份恢复，或用 agent --reset 清除。", e);
        }
    }

    void save(AgentTurn.Conversation turn) throws IOException {
        var tmp = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(tmp)) { OpenAI.JSON.toJson(turn, writer); }
            Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    void reset() throws IOException { Files.deleteIfExists(path); }
}

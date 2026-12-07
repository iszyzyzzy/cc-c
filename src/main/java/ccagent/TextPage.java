package ccagent;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.ByteBuffer;
import static java.nio.charset.StandardCharsets.UTF_8;

final class TextPage {
    static final int SIZE = 8192;

    static long offset(JsonObject args) throws IOException {
        try {
            long n = new java.math.BigDecimal(OpenAI.required(args, "offset")).longValueExact();
            if (n >= 0) return n;
        } catch (ArithmeticException | NumberFormatException ignored) {}
        throw new IOException("offset 须为从 0 开始的整数字节位置。");
    }

    static AgentTurn.Result decode(long offset, ByteBuffer data) {
        var page = data.slice();
        if (page.hasRemaining() && (page.get(0) & 0xc0) == 0x80)
            return new AgentTurn.Result(false, "offset 落在 UTF-8 字符中间，请用上一页的 next_offset。");
        Long next = null;
        if (page.remaining() > SIZE) {
            int end = SIZE;
            // 多读一个字节，既能判断末页，也不会把中文字符拆在两页之间。
            while (end > 0 && (page.get(end) & 0xc0) == 0x80) end--;
            page.limit(end);
            next = offset + end;
        }
        return new AgentTurn.Result(true, UTF_8.decode(page).toString(), next);
    }
}

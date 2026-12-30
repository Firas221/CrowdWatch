package crowdwatch.util;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Reads text files that people made with other programs: a venue, a drill, a list of counts. */
public final class TextFile {
    private static final char MARK = '\uFEFF';

    private TextFile() {}

    /**
     * @return the file's text, without the invisible mark that Excel and Notepad put in front of it
     * @throws IOException if it cannot be read, with a message that helps if it was saved in another encoding
     */
    public static String read(Path file) throws IOException {
        try {
            return withoutMark(Files.readString(file, StandardCharsets.UTF_8));
        } catch (CharacterCodingException e) {
            throw new IOException(file.getFileName() + " is not saved as UTF-8: save it again with that encoding", e);
        }
    }

    /** @return the text without the invisible mark in front */
    public static String withoutMark(String text) {
        return !text.isEmpty() && text.charAt(0) == MARK ? text.substring(1) : text;
    }
}

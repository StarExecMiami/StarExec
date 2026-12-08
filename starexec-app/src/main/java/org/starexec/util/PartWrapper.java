package org.starexec.util;

import jakarta.servlet.http.Part;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import org.apache.commons.io.IOUtils;

public class PartWrapper {
    Part p = null;
    private String filePath = null;

    public PartWrapper(Part p) {
        this.p = p;

        setFilenameFromHeaders();
    }

    private void setFilenameFromHeaders() {
        for (String header : p.getHeader("content-disposition").split(";")) {
            if (header.trim().startsWith("filename=")) {
                String filename =
                        header.substring(header.indexOf('=') + 1).trim().replace("\"", "");
                if (filename.contains("..")
                        || filename.contains("/")
                        || filename.contains("\\")
                        || filename.contains(":")
                        || filename.equals(".")
                        || filename.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException("Uploaded filename must be a single safe path component");
                }
                this.filePath = filename;
                return;
            }
        }
    }

    public void delete() throws IOException {
        p.delete();
    }

    public boolean isFile() {
        return getFilePath() != null;
    }

    public String getFilePath() {
        return filePath;
    }

    public String getName() {
        return Paths.get(filePath).getFileName().toString();
    }
    /**
     * Retrieves the contents of this Part as a string using UTF-8
     * character encoding
     * @return
     * @throws IOException
     */
    public String getString() throws IOException {
        return IOUtils.toString(this.p.getInputStream(), StandardCharsets.UTF_8);
    }

    /**
     * Writes out this part to the given file.
     * @param f
     * @throws IOException
     */
    public void write(File f) throws IOException {
        try (FileOutputStream output = new FileOutputStream(f)) {
            IOUtils.copy(this.p.getInputStream(), output);
        }
    }
}

package com.mordor.kelly.kelsy.document;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Path;

public interface DocumentFormatHandler {
    String extension();

    JsonNode inspect(Path original) throws IOException;
}

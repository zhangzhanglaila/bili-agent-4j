package com.agent4j.bilibili.util;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 句子感知的文本切分工具。
 * 优先按句末标点 / 换行切分，避免在句中硬切导致 embedding 与 BM25 统计质量下降；
 * 在字符预算内保留相邻块的重叠上下文。
 */
public final class TextChunker {

    private static final Pattern SENTENCE_BOUNDARY_RE = Pattern.compile("(?<=[。！？!?；;.])\\s*|\\n+");

    private TextChunker() {
    }

    /**
     * 将文本切分为句子感知的重叠分块。
     *
     * @param text      原始文本
     * @param chunkSize 每块最大字符数
     * @param overlap   相邻块重叠字符数
     * @return 非空分块列表
     */
    public static List<String> splitText(String text, int chunkSize, int overlap) {
        String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) {
            return List.of();
        }
        int size = Math.max(32, chunkSize);
        int overlapSize = Math.max(0, Math.min(overlap, size / 2));

        List<String> sentences = splitSentences(clean);
        if (sentences.isEmpty()) {
            return List.of();
        }

        List<String> pieces = new ArrayList<>();
        for (String sentence : sentences) {
            if (sentence.length() <= size) {
                pieces.add(sentence);
                continue;
            }
            for (String part : hardSplit(sentence, size, overlapSize)) {
                pieces.add(part);
            }
        }

        List<String> chunks = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int currentLength = 0;
        for (String piece : pieces) {
            int pieceLength = piece.length();
            if (!current.isEmpty() && currentLength + pieceLength > size) {
                chunks.add(String.join("\n", current).trim());
                List<String> kept = new ArrayList<>();
                int keptLength = 0;
                for (int index = current.size() - 1; index >= 0; index--) {
                    String previous = current.get(index);
                    int previousLength = previous.length();
                    if (keptLength + previousLength > overlapSize && !kept.isEmpty()) {
                        break;
                    }
                    if (previousLength > overlapSize && kept.isEmpty()) {
                        break;
                    }
                    kept.add(0, previous);
                    keptLength += previousLength;
                }
                current = kept;
                currentLength = keptLength;
                if (!current.isEmpty() && currentLength + pieceLength > size) {
                    current = new ArrayList<>();
                    currentLength = 0;
                }
            }
            current.add(piece);
            currentLength += pieceLength;
        }
        if (!current.isEmpty()) {
            chunks.add(String.join("\n", current).trim());
        }
        List<String> result = new ArrayList<>();
        for (String chunk : chunks) {
            if (!chunk.isEmpty()) {
                result.add(chunk);
            }
        }
        return result;
    }

    private static List<String> splitSentences(String text) {
        List<String> parts = new ArrayList<>();
        for (String part : SENTENCE_BOUNDARY_RE.split(text)) {
            if (part != null) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    parts.add(trimmed);
                }
            }
        }
        return parts;
    }

    private static List<String> hardSplit(String sentence, int size, int overlap) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        while (start < sentence.length()) {
            int end = Math.min(sentence.length(), start + size);
            String part = sentence.substring(start, end).trim();
            if (!part.isEmpty()) {
                parts.add(part);
            }
            if (end >= sentence.length()) {
                break;
            }
            start = Math.max(end - overlap, start + 1);
        }
        return parts;
    }
}

package dev.portfolio.shortener.link;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodeGeneratorTest {

    private final CodeGenerator generator = new CodeGenerator();

    @Test
    void codesHaveFixedLengthAndBase62Characters() {
        for (int i = 0; i < 1_000; i++) {
            String code = generator.next();
            assertEquals(CodeGenerator.LENGTH, code.length());
            assertTrue(code.matches("[0-9A-Za-z]+"), code);
        }
    }

    @Test
    void codesAreEffectivelyUnique() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            seen.add(generator.next());
        }
        assertEquals(100_000, seen.size());
    }
}

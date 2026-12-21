/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Executable demo composition root.
 *
 * @author kongweiguang
 */
@SpringBootApplication
public class DemoApplication {

    /**
     * Keeps the executable entry point in the demo module rather than the reusable starter.
     *
     * @param args command-line arguments passed to Spring Boot
     */
    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }
}

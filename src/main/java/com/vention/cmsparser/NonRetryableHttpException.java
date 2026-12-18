package com.vention.cmsparser;

import java.io.IOException;

/**
 * Исключение для постоянных HTTP-ошибок (4xx кроме 408/429), которые не имеет смысла повторять.
 */
public class NonRetryableHttpException extends IOException {
    NonRetryableHttpException(String message) {
        super(message);
    }
}
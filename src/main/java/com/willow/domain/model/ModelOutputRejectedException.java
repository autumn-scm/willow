package com.willow.domain.model;

/**
 * A model's output (a plan, an edit, a generated file) was refused by Willow's own checks.
 * This is an expected outcome, reported on the forge, not a fault in Willow, so it is logged without a stack trace.
 */
public class ModelOutputRejectedException extends IllegalArgumentException {

    public ModelOutputRejectedException(String message) {
        super(message);
    }

    public ModelOutputRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}

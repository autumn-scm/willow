package com.willow.domain.model;

/**
 * Thrown when an atomic Willow run reaches its configured token or EUR cost ceiling.
 */
public class BudgetExceededException extends RuntimeException {

    public BudgetExceededException(String message) {
        super(message);
    }
}

package com.example.reconciliation;

import java.util.List;

/**
 * @param disagreements  records at rest that contradict each other
 * @param inFlight       contradictions that involve a record that changed too recently to judge
 * @param needsAttention orders the saga has handed to a person
 */
record Report(List<Finding> disagreements, List<Finding> inFlight, List<Finding> needsAttention) {
}

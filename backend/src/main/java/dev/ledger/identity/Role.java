package dev.ledger.identity;

/**
 * Workspace roles, ordered by privilege. Each role includes the permissions of the roles below it.
 *
 * <ul>
 *   <li>VIEWER: read every screen, export.</li>
 *   <li>OPERATOR: create transfers, import statements, resolve reconciliation exceptions.</li>
 *   <li>REVIEWER: decide risk cases (never their own transfers), reverse transfers.</li>
 *   <li>ADMIN: create and fund accounts, freeze/close, configure risk rules, requeue events.</li>
 * </ul>
 */
public enum Role {
    VIEWER, OPERATOR, REVIEWER, ADMIN;

    public boolean atLeast(Role other) {
        return ordinal() >= other.ordinal();
    }
}

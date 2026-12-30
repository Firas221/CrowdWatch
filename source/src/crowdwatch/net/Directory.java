package crowdwatch.net;

import java.util.Hashtable;
import java.util.Locale;
import javax.naming.AuthenticationException;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.OperationNotSupportedException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.InitialDirContext;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import crowdwatch.ds.LinkedList;

/**
 * Checks a password against the company directory (LDAP, or Active Directory over LDAP) by
 * signing in to it as the user ("bind"). When groups are set for the roles, it then reads which
 * groups the user is in, still signed in as the user, and gives the CrowdWatch role of the highest
 * one. Nothing is stored.
 * <p>
 * Settings (system properties or environment variables):
 * <ul>
 * <li>{@code crowdwatch.ldapUrl} / {@code CROWDWATCH_LDAP_URL}: e.g. {@code ldaps://dc1.venue.local:636}
 * (use ldaps:// so the password is encrypted on the network);</li>
 * <li>{@code crowdwatch.ldapUser} / {@code CROWDWATCH_LDAP_USER}: how a user name becomes the
 * directory's login, {0} standing for the name: {@code {0}@venue.local} for Active Directory,
 * {@code uid={0},ou=people,dc=venue,dc=local} for OpenLDAP (default {@code {0}});</li>
 * <li>{@code crowdwatch.ldapAdminGroup}, {@code crowdwatch.ldapOfficerGroup},
 * {@code crowdwatch.ldapOperatorGroup} / {@code CROWDWATCH_LDAP_ADMIN_GROUP} ...: the group for
 * each role, by its full name ({@code CN=CW-Officers,OU=Groups,DC=venue,DC=local}) or its short
 * name ({@code CW-Officers}); a user in several gets the highest role, a user in none is refused;</li>
 * <li>{@code crowdwatch.ldapBase} / {@code CROWDWATCH_LDAP_BASE}: where users and groups are looked
 * up, e.g. {@code DC=venue,DC=local}; by default taken from the login ({@code venue.local} or the
 * {@code dc=} parts of the user's name).</li>
 * </ul>
 * Groups are read from the user's {@code memberOf} attribute (Active Directory, and OpenLDAP with
 * the memberof overlay) and from groups that list the user as {@code member}, {@code uniqueMember}
 * or {@code memberUid}. Groups inside groups are not followed.
 */
public final class Directory {
    private Directory() {}

    /**
     * Outcome of a sign-in.
     *
     * @param passwordRight true if the directory accepted the name and password
     * @param role          the role from the user's groups, or null when no groups are set
     * @param refused       why the user may not sign in even with the right password, or null
     * @param problem       why the directory could not be asked (then nothing is known about the password), or null
     */
    public record Check(boolean passwordRight, Accounts.Role role, String refused, String problem) {
        /** @return true if the user may sign in */
        public boolean ok() {
            return passwordRight && refused == null && problem == null;
        }

        static Check wrong() {
            return new Check(false, null, null, null);
        }

        static Check problem(String why) {
            return new Check(false, null, null, why);
        }
    }

    // questions to the directory at the same time; one that hangs must not use up the server's threads
    private static final java.util.concurrent.Semaphore ASKING = new java.util.concurrent.Semaphore(8, true);

    private static final String[][] GROUPS = {
        {"crowdwatch.ldapAdminGroup", "CROWDWATCH_LDAP_ADMIN_GROUP"},
        {"crowdwatch.ldapOfficerGroup", "CROWDWATCH_LDAP_OFFICER_GROUP"},
        {"crowdwatch.ldapOperatorGroup", "CROWDWATCH_LDAP_OPERATOR_GROUP"}
    };
    private static final Accounts.Role[] GROUP_ROLES = {
        Accounts.Role.ADMIN, Accounts.Role.OFFICER, Accounts.Role.OPERATOR
    };

    /** @return the directory's address, or null if none is set */
    public static String url() {
        return setting("crowdwatch.ldapUrl", "CROWDWATCH_LDAP_URL");
    }

    /** @return true if a directory is set and a group is set for at least one role, so roles come from the directory */
    public static boolean groupsSet() {
        if (url() == null) return false;
        for (String[] g : GROUPS) if (setting(g[0], g[1]) != null) return true;
        return false;
    }

    /** @return true if an unknown name may be a new person from the directory, whose account is made at the first sign-in */
    static boolean mayMakeAccount(String name) {
        return name != null && name.trim().matches("[A-Za-z0-9._-]{2,40}") && groupsSet();
    }

    private static String setting(String prop, String env) {
        String v = System.getProperty(prop);
        if (v == null || v.isBlank()) v = System.getenv(env);
        return v == null || v.isBlank() ? null : v.trim();
    }

    /**
     * Signs in to the directory as the user and, when groups are set for the roles, reads the
     * user's groups.
     *
     * @return passwordRight false if the directory refuses the name and password; problem set if it is not set, cannot
     *         be reached or does not answer in time; refused set if (with groups set) the user is in none of them;
     *         otherwise the role from the groups, or null when no groups are set
     */
    public static Check check(String name, String password) {
        String url = url();
        if (url == null) return Check.problem("no address is set (CROWDWATCH_LDAP_URL)");
        if (name == null || password == null || password.isEmpty())
            return Check.wrong(); // an empty password would be an anonymous bind
        if (!name.matches("[A-Za-z0-9._-]{1,64}"))
            return Check.wrong(); // no characters that change the meaning of the login
        try {
            if (!ASKING.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
                return Check.problem("too many sign-ins are waiting for it");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Check.problem("the server is stopping");
        }
        try {
            return ask(url, name, password);
        } finally {
            ASKING.release();
        }
    }

    private static Check ask(String url, String name, String password) {
        String pattern = setting("crowdwatch.ldapUser", "CROWDWATCH_LDAP_USER");
        String principal = (pattern == null ? "{0}" : pattern).replace("{0}", name);
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, url);
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, principal);
        env.put(Context.SECURITY_CREDENTIALS, password);
        env.put("com.sun.jndi.ldap.connect.timeout", "5000");
        env.put("com.sun.jndi.ldap.read.timeout", "5000");
        InitialDirContext ctx;
        try {
            ctx = new InitialDirContext(env);
        } catch (AuthenticationException | OperationNotSupportedException e) {
            // wrong name or password; or the account is locked or switched off in the directory
            return Check.wrong();
        } catch (NamingException e) {
            return Check.problem(why(e));
        }
        try {
            if (!groupsSet()) return new Check(true, null, null, null);
            Accounts.Role role = roleFor(groups(ctx, name, principal));
            return role == null
                    ? new Check(true, null, "not in any CrowdWatch group in the company directory", null)
                    : new Check(true, role, null, null);
        } catch (NamingException e) {
            return Check.problem("it did not say which groups the user is in: " + why(e));
        } finally {
            try {
                ctx.close();
            } catch (NamingException ignored) {
            }
        }
    }

    // the innermost message says what really happened, for example "Connection refused"
    private static String why(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        return m.replace((char) 0, ' ').trim();
    }

    /** @return the highest role whose group is in the list, or null if none is */
    static Accounts.Role roleFor(LinkedList<String> groups) {
        for (int k = 0; k < GROUPS.length; k++) {
            String want = setting(GROUPS[k][0], GROUPS[k][1]);
            if (want == null) continue;
            for (String g : groups) if (sameGroup(g, want)) return GROUP_ROLES[k];
        }
        return null;
    }

    /** @return true if a group's full name matches a setting given as a full or short name */
    static boolean sameGroup(String dn, String want) {
        try {
            LdapName have = new LdapName(dn);
            if (want.contains("=")) return have.equals(new LdapName(want));
            if (have.isEmpty()) return false;
            Rdn first = have.getRdn(have.size() - 1);
            return String.valueOf(first.getValue()).equalsIgnoreCase(want);
        } catch (NamingException | IllegalArgumentException e) {
            return dn.equalsIgnoreCase(want);
        }
    }

    /** @return the full names of the groups the user is in, read while signed in as the user */
    private static LinkedList<String> groups(InitialDirContext ctx, String name, String principal)
            throws NamingException {
        LinkedList<String> out = new LinkedList<>();
        String base = base(principal);
        String dn = null;
        SearchControls user =
                new SearchControls(SearchControls.SUBTREE_SCOPE, 2, 5000, new String[] {"memberOf"}, false, false);
        NamingEnumeration<SearchResult> found = ctx.search(
                base, "(|(sAMAccountName={0})(uid={0})(userPrincipalName={1}))", new Object[] {name, principal}, user);
        try {
            if (found.hasMore()) {
                SearchResult r = found.next();
                dn = r.getNameInNamespace();
                addAll(out, r.getAttributes());
            }
        } finally {
            found.close();
        }
        if (dn == null && principal.contains("=")) {
            dn = principal;
            addAll(out, ctx.getAttributes(new LdapName(dn), new String[] {"memberOf"}));
        }
        if (dn == null) return out;
        SearchControls lists = new SearchControls(SearchControls.SUBTREE_SCOPE, 500, 5000, new String[0], false, false);
        NamingEnumeration<SearchResult> in =
                ctx.search(base, "(|(member={0})(uniqueMember={0})(memberUid={1}))", new Object[] {dn, name}, lists);
        try {
            while (in.hasMore()) {
                String g = in.next().getNameInNamespace();
                if (!out.contains(g)) out.addLast(g);
            }
        } finally {
            in.close();
        }
        return out;
    }

    private static void addAll(LinkedList<String> out, Attributes attrs) throws NamingException {
        Attribute a = attrs == null ? null : attrs.get("memberOf");
        if (a == null) return;
        NamingEnumeration<?> v = a.getAll();
        while (v.hasMore()) {
            String g = String.valueOf(v.next());
            if (!out.contains(g)) out.addLast(g);
        }
    }

    /** @return where to look users and groups up: the setting, or the dc= parts of the login, or its domain */
    static String base(String principal) {
        String set = setting("crowdwatch.ldapBase", "CROWDWATCH_LDAP_BASE");
        if (set != null) return set;
        StringBuilder sb = new StringBuilder();
        if (principal.contains("=")) {
            for (String part : principal.split(","))
                if (part.trim().toLowerCase(Locale.ROOT).startsWith("dc="))
                    sb.append(sb.length() == 0 ? "" : ",").append(part.trim());
        } else if (principal.contains("@")) {
            for (String part : principal.substring(principal.indexOf('@') + 1).split("\\."))
                if (!part.isBlank())
                    sb.append(sb.length() == 0 ? "" : ",").append("DC=").append(part);
        }
        return sb.toString();
    }
}

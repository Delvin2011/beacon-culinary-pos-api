package com.optimumscs.pos.imports;

import com.optimumscs.pos.auth.RecentPasswordCheck;
import com.optimumscs.pos.auth.invite.InviteAdminDtos.IssueRequest;
import com.optimumscs.pos.auth.invite.InvitePurpose;
import com.optimumscs.pos.auth.invite.InviteService;
import com.optimumscs.pos.staff.StaffRequests;
import com.optimumscs.pos.staff.StaffService;
import com.optimumscs.pos.users.Role;
import com.optimumscs.pos.users.User;
import com.optimumscs.pos.users.UserRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * T3-4: staff, as invites, through StaffService and InviteService (the Staff screen's "send a set-up link"). NAME,
 * EMAIL (needed for the roles that sign in with a password), ROLE (ADMIN, CASHIER, KITCHEN, BARISTA, HEAD CHEF,
 * STOCK ADMIN, STOCK CLERK). A new person is created without a password or PIN and gets a STAFF_SETUP link; the
 * apply response carries each link once (no email is sent). Never a password or PIN from the file.
 *
 * <p>A row matches a person by email, ignoring case; a row without an email (the PIN-only roles) by name among the
 * people without an email. A match is never invited again, whether or not they accepted (a new link comes from the
 * Staff screen); a changed name or role goes through StaffService's update and its rules. Inviting an admin needs a
 * recent password sign-in, as on the screen.
 */
@Component
class StaffImporter implements Importer {
    private static final Map<String, String> COLUMNS = ImportErrors.columns(
            "name", "NAME", "email", "EMAIL", "role", "ROLE", "credentials", "ROLE");

    private final StaffService staff;
    private final InviteService invites;
    private final UserRepository users;
    private final RecentPasswordCheck recentPasswordCheck;

    StaffImporter(StaffService staff, InviteService invites, UserRepository users, RecentPasswordCheck recentPasswordCheck) {
        this.staff = staff;
        this.invites = invites;
        this.users = users;
        this.recentPasswordCheck = recentPasswordCheck;
    }

    @Override
    public String type() {
        return "staff";
    }

    @Override
    public List<List<String>> template() {
        return List.of(List.of("NAME", "EMAIL", "ROLE"),
                List.of("Thandi Mokoena", "thandi@example.com", "HEAD CHEF"),
                List.of("Sipho Dlamini", "", "CASHIER"));
    }

    @Override
    public void run(CsvFile file, ImportResult result, boolean apply) {
        var name = file.column("NAME", "STAFF NAME", "FULL NAME");
        var email = file.column("EMAIL", "EMAIL ADDRESS", "E MAIL");
        var role = file.column("ROLE");
        if (name == null || role == null) {
            result.error(null, "The file needs NAME and ROLE columns (and EMAIL for the roles that sign in with a password).");
            return;
        }
        var everyone = users.findAll();
        var created = new ArrayList<Created>();

        for (var row : file.rows()) {
            result.attempt(row.number(), COLUMNS, () -> {
                var rowName = ImportCells.required(row.cell(name), "NAME");
                var rowRole = ImportCells.choice(row.cell(role), Role.class, "ROLE");
                var rowEmail = row.cell(email).isBlank() ? null : row.cell(email).strip().toLowerCase(Locale.ROOT);
                if (rowEmail != null) {
                    result.claim(row.number(), "email:" + rowEmail, earlier -> "EMAIL is also in row " + earlier);
                } else {
                    result.claim(row.number(), "name:" + rowName, earlier -> "'" + rowName + "' without an EMAIL is also in row " + earlier);
                }

                var existing = match(rowName, rowEmail, everyone);
                if (existing == null) {
                    created.add(new Created(row.number(), create(rowName, rowEmail, rowRole), rowName));
                    result.created();
                } else if (existing.getName().equals(rowName) && existing.getRole() == rowRole) {
                    result.unchanged();
                } else {
                    var request = new StaffRequests.Update();
                    request.setName(rowName);
                    request.setRole(rowRole);
                    request.setEmail(rowEmail);
                    staff.update(existing.getId(), request);
                    result.updated();
                }
            });
        }

        // The links, once every row is good, so a refused file never issues one (nor logs it issued). A validation
        // issues none: it checks the admin's recent sign-in instead, as issuing an admin's link would.
        for (var person : created) {
            result.attempt(person.row(), COLUMNS, () -> {
                if (!apply || result.hasErrors()) {
                    if (person.role() == Role.ADMIN) {
                        recentPasswordCheck.require("send a sign-in link to another admin");
                    }
                    return;
                }
                var issued = invites.issue(person.id(), new IssueRequest(InvitePurpose.STAFF_SETUP, null));
                result.link(new ImportResult.IssuedLink(person.row(), person.id(), person.name(), issued.token(),
                        issued.link(), issued.expiresAt()));
            });
        }
    }

    private record Created(int row, PersonId person, String name) {
        long id() {
            return person.id();
        }

        Role role() {
            return person.role();
        }
    }

    private record PersonId(long id, Role role) {
    }

    /** The person, without a password or PIN, through the Staff screen's create with setup INVITE (no link yet). */
    private PersonId create(String name, String email, Role role) {
        var request = new StaffRequests.Create();
        request.setName(name);
        request.setRole(role);
        request.setEmail(email);
        request.setSetup(StaffRequests.Setup.INVITE);
        var dto = staff.create(request);
        return new PersonId(dto.id(), dto.role());
    }

    /** The person a row is: by email when it has one, else by name among people without an email. */
    private static User match(String name, String email, List<User> everyone) {
        if (email != null) {
            return everyone.stream().filter(u -> email.equalsIgnoreCase(u.getEmail())).findFirst().orElse(null);
        }
        var found = everyone.stream()
                .filter(u -> u.getEmail() == null && u.getName() != null && u.getName().strip().equalsIgnoreCase(name))
                .toList();
        if (found.size() > 1) {
            throw new ImportResult.RowProblem("There are " + found.size() + " people called '" + name
                    + "' without an email: rename one on the Staff screen first");
        }
        return found.isEmpty() ? null : found.get(0);
    }
}

# CSV import in the customer's back office (T3-4)

A customer's admin (or an OptimumSCS person invited as an admin) loads the customer's data from CSV files in the
customer's own back office: locations, meal periods, stock items, menu items, recipes and staff. Each file is
checked first (validate: nothing saved), then saved all or nothing (apply). Every row goes through the same service,
and so the same rules, as the back-office screen for that data; the import adds no rules of its own beyond reading
the file and matching rows to records.

The columns follow the owner's PLU master spreadsheet, so a customer can copy their existing sheets (section 6).

## 1. What can be imported

| Template / data | Imported | How |
|---|---|---|
| Locations (primary and secondary) | Yes | `locations`, through the Locations screen's service |
| Meal periods | Yes | `meal-periods`, through the Meal periods screen's service |
| Stock items (Master Template) | Yes, without COST | `stock-items`, through Ingredient Master's service |
| Menu items (PLU Template) | Yes, without POPUPS; MODIFY rows skipped | `menu-items`, through the menu screens' services |
| Recipes (Costings and recipes) | Yes | `recipes`, on a component of the item's name (section 2.5) |
| Staff | Yes, as invites | `staff`, through the Staff screen's services |
| Tills | **No** | A till is registered from the browser that becomes the till (it gets a device cookie); a file can't do that |
| COST (stock items) | **No** | Not modelled: a stock item's cost comes from its GRVs. Reported in the result's notes |
| POPUPS (choice groups) | **No** | Not modelled: the system has no choice groups. Reported |
| Modifiers (items in a MODIFY department, e.g. "NO ONION") | **No** | Not modelled: the system has no modifiers. Those rows are skipped and reported, so they never appear on the till as items for sale |
| PORTION as a unit | **No** | Not a unit the system has; such a row is refused, with the units it has |

## 2. The templates

`GET /admin/imports/{type}/template` returns each one (header and two example rows, UTF-8 with a byte order mark so
Excel keeps accents). Headers are matched ignoring case, spaces and punctuation ("Selling Price VAT Incl" and
"SELLING_PRICE_VAT_INCL" are the same); columns may be in any order; extra columns are ignored.

### 2.1 Locations: `NAME, KIND, SORT ORDER`

| Column | Required | Field |
|---|---|---|
| NAME | Yes | The location's name (at most 50 characters) |
| KIND | No (SECONDARY) | PRIMARY or SECONDARY |
| SORT ORDER | No | 0–9999; a new location goes last without one |

### 2.2 Meal periods: `NAME, START, END, SORT ORDER`

| Column | Required | Field |
|---|---|---|
| NAME | Yes | The period's name |
| START, END | Yes (not for All Day) | HH:mm; `7:00` reads as `07:00`; no overnight periods; periods may not overlap |
| SORT ORDER | No | 0–9999 |

A new period is a timed period for set meals, as on the screen. The All Day period takes no times.

### 2.3 Stock items: `NAME, UNIT, COST, COUNT SHEET`

| Column | Required | Field |
|---|---|---|
| NAME | Yes | The stock item's name |
| UNIT | Yes | KG, LITRE, EACH, LOAF, ROLL, PACK, DOZEN, BOX or PAIR |
| COST | No | Not imported (section 1) |
| COUNT SHEET | Yes | The count sheet, matched by name ignoring case; created when missing (NONE is a count sheet like any other) |

A stock item's item code, VAT code and active flag are kept as they are.

### 2.4 Menu items: `ITEM, SELLING PRICE VAT INCL, DTAB, POPUPS, GROUP`

| Column | Required | Field |
|---|---|---|
| ITEM | Yes | The item's name |
| SELLING PRICE VAT INCL | Yes | The till price, VAT included; 0 or more |
| DTAB | Yes | The department: a subcategory of the menu, created when missing. `Set meals` is allowed (items may sit there directly); the other group names are not departments |
| POPUPS | No | Not imported (section 1) |
| GROUP | No | SET MEALS, LIGHT MEALS or BEVERAGES: the fixed group a new department goes under. Blank: the one group that already has the department, else LIGHT MEALS |

An existing item keeps its description, station, stock warning, components and active flag. A new beverage is made at
the BAR (Cold beverages: NONE), as on the screen; set meals and light meals in the KITCHEN.

### 2.5 Recipes: `PLU ITEM, INGREDIENT, QUANTITY, UNIT ON MASTERFILE`

One row per ingredient of a menu item.

| Column | Required | Field |
|---|---|---|
| PLU ITEM | Yes | The menu item; it must exist |
| INGREDIENT | Yes | The stock item; it must exist |
| QUANTITY | Yes | For one portion, in the stock item's unit: 0.140 for 140 g of a KG item |
| UNIT ON MASTERFILE | No | Checked against the stock item's unit; a different unit is refused |
| DTAB | No | Only to tell apart items of the same name in different departments |

The system keeps recipes on components, written for a batch. A menu item's recipe is kept on a **component of the
item's name** with a **batch of 1 portion**, linked to the item alongside its other components (the component is
created when missing, extra price 0). A re-import replaces that item's ingredient lines, as the recipe screen does. A
light meal then deducts these ingredients from its station's location when sold; beverages are never stock-tracked,
and set meals deduct through daily planning. A component of that name that already has a recipe for a batch of more
than one portion is someone's batch recipe and is never overwritten (the row is refused).

### 2.6 Staff: `NAME, EMAIL, ROLE`

| Column | Required | Field |
|---|---|---|
| NAME | Yes | The person's name |
| EMAIL | For ADMIN, HEAD CHEF, STOCK ADMIN, STOCK CLERK | How they sign in with a password; not used by the PIN-only roles |
| ROLE | Yes | ADMIN, CASHIER, KITCHEN, BARISTA, HEAD CHEF, STOCK ADMIN or STOCK CLERK |

A new person is created **without a password or PIN** and gets a set-up link (STAFF_SETUP), as "send a set-up link"
on the Staff screen. The apply response carries each new person's link and token **once**; no email is sent, the
admin passes the links on. Nothing about a link is stored except its hash, and nothing is logged. A validation issues
no links. Inviting an admin needs a recent password sign-in, as on the screen.

## 3. Keys: safe to repeat

Each row matches an existing record by a natural key and updates it; a row that would change nothing is
**unchanged** and calls no service. Nothing is duplicated, and **rows absent from the file are never deleted or
deactivated**. A key twice in one file is refused (the second row names the first).

| Data | Key |
|---|---|
| Locations | KIND PRIMARY: the one primary location (a different name renames it). Otherwise the name, ignoring case. A row whose only match is deactivated is refused: activate it on the screen first |
| Meal periods | The name, ignoring case |
| Stock items | The name, ignoring case. Two existing stock items of that name: refused |
| Menu items | The name within its department, ignoring case. Two existing items of that name there: refused. A deactivated department is refused |
| Recipes | The menu item (and its component of the same name); lines by stock item |
| Staff | The email, ignoring case; without an email, the name among people without an email. A match is **never invited again**, accepted or not (a new link comes from the Staff screen); a changed name or role goes through the Staff screen's update and its rules |

## 4. Order

Import in this order, each its own file:

1. Locations
2. Meal periods
3. Stock items
4. Menu items
5. Recipes
6. Staff (any time)

The order is enforced by the rows themselves: a recipe naming a stock item or menu item that doesn't exist yet is
refused with its row ("The stock item 'Rice' doesn't exist: import stock items first"). Count sheets and departments
are created as needed, so they need no file of their own.

## 5. The run

| Call | What it does |
|---|---|
| `GET /admin/imports/{type}/template` | The template |
| `POST /admin/imports/{type}/validate` (multipart `file`) | Runs every row through the services in one transaction and **always rolls back**. 200 with what an apply would do and every error |
| `POST /admin/imports/{type}/apply` (multipart `file`) | The same, and **commits only when no row has an error**: all or nothing. 200 when saved; 400 with every error when not. `Cache-Control: no-store` |

`{type}` is `locations`, `meal-periods`, `stock-items`, `menu-items`, `recipes` or `staff`; anything else is 404.

```json
{
  "type": "menu-items", "applied": true, "rows": 4,
  "summary": { "create": 2, "update": 1, "unchanged": 0, "skipped": 1 },
  "errors": [ { "row": 12, "message": "SELLING PRICE VAT INCL is missing" } ],
  "notes": [ "POPUPS isn't imported: the system doesn't have choice groups yet." ],
  "invites": [ { "row": 2, "staffId": 41, "name": "…", "token": "…", "link": "https://…/invite#t=…", "expiresAt": "…" } ]
}
```

- `row` is the line in the file, the header being row 1, as Excel numbers it; null for a problem with the whole file.
- Every row is checked, so every error comes back at once. A row's field errors use the file's column names and come
  in the file's column order.
- `invites` only in an apply of staff that saved.
- A row the database itself refuses (not one of the services' rules) stops the run: nothing is saved, and the row is
  named. Only the exception's type is logged.

**Who and where.** ADMIN only (`/admin/**` in `AdminSecurityRules`); other roles get 403. At the customer's own
address like every back-office call, so an import only ever reaches that customer's database (the cross-customer suite
proves it). The back office signs requests with a bearer token and has no CSRF cookie to protect, so imports, like the
screens, need no CSRF token.

**Audit.** Every apply, saved or refused, is a row in the customer's own `import_runs` (V117, insert-only): when, who
(id and name), which file type, the rows in the file and the counts, `APPLIED` or `REFUSED` with the number of errors.
Validations are not recorded. No row of the file is kept. The log has one line per apply with the type, the counts
and the admin's id; never a name, an email or a row's contents.

## 6. Limits and file format

| | |
|---|---|
| Size | 1 MB (uploads up to 2 MB are accepted so this message, not the server's, comes back) |
| Rows | 5,000 data rows per file |
| Encoding | UTF-8, with or without a byte order mark. Anything else is refused whole, with how to save it from Excel |
| Separator | Comma, semicolon or tab: whichever appears most in the header row outside quotes (comma on a tie) |
| Quotes | `"…"` cells may hold the separator, `""` for a quote, and line breaks |
| Blank rows | Skipped |
| Numbers | One decimal mark, a dot or a comma: `45.00`, `45,00`. Spaces (also non-breaking) as thousands separators: `1 250,00`. An optional leading `R`. A dot and a comma together (`1,250.00`) is refused as ambiguous. `1,250` is 1.25 |

## 7. Moving the owner's spreadsheet into the templates

1. Open the PLU master workbook in Excel. For each sheet (PLU Template, Master Template, Costings and recipes), copy
   the rows into the matching template downloaded from the back office, keeping the header row as it is. Columns the
   templates don't have can stay; they are ignored.
2. **Stock items (Master Template).** Replace any PORTION unit with one the system has (usually EACH). COST can stay; it
   is reported and ignored. COUNT SHEET names are matched ignoring case; new ones are created.
3. **Menu items (PLU Template).** Add a GROUP column where a department should go under Set meals or Beverages; blank
   means Light meals for a new department. POPUPS can stay (reported). MODIFY rows can stay (skipped).
4. **Recipes (Costings and recipes).** One row per ingredient; QUANTITY for one portion in the stock item's unit (grams
   become KG: 140 g is 0.140). UNIT ON MASTERFILE should be the stock item's unit or blank.
5. **Save As → "CSV UTF-8 (Comma delimited)"**, one file per template. A South African Excel may save with semicolons
   and comma decimals; both are read.
6. In the back office, import in the order of section 4: **validate** each file, fix the rows it lists, then
   **apply**. Re-applying a corrected file is safe: what is already there is matched, not duplicated.
7. Staff: hand each new person their link from the apply response (it is shown once).

## 8. Tests

| Test | What it proves |
|---|---|
| `CsvFileTest` (9), `CsvNumbersTest` (26) | UTF-8 with or without a BOM, other encodings refused; separator detection; quoted cells; Excel row numbers; limits; prices with a dot or comma |
| `ImportErrorsTest` (2) | A service's rule as a row's error, in the file's column order |
| `ImportLocationsAndPeriodsIntegrationTests` (11) | The run: validate saves and records nothing; apply saves all or nothing and is recorded; a re-import is unchanged; every error with its row; an unreadable file; templates; unknown type; ADMIN only. Locations and meal periods through their services' rules |
| `ImportStockAndMenuIntegrationTests` (6) | Stock items and menu items: valid, re-import, errors; count sheets and departments created; COST, POPUPS and MODIFY reported |
| `ImportRecipesIntegrationTests` (4) | Recipes on the item's component; the light meal tracked; re-import; unknown stock and menu items refused with the row; a batch recipe never overwritten |
| `ImportStaffIntegrationTests` (3) | Invites without passwords; links only in a saved apply; no re-invite of accepted (or any existing) staff; errors; no name, email or token in the log |
| `CrossCustomerImportIntegrationTests` (1, cross-customer suite) | An import at alpha never touches bravo |

## 9. Open items

- The back-office screens for importing (upload, show errors by row, the staff links): the frontend.
- The existing uploads (`/admin/ingredients/bulk-import`, `/admin/component-catalog/bulk-import`,
  `/admin/grv/bulk-import`) still save through repositories with rules of their own; moving them onto these importers
  or retiring them is left for later.
- Choice groups (POPUPS) and modifiers, PORTION as a unit, and a stock item's cost: not modelled; each is its own
  slice if wanted.
- A deactivated location, department or person is never reactivated by an import.

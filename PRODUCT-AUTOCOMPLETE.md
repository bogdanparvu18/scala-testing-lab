# Product search and explicit RxCUI bindings

## Start a service for the editor session

From this repository, with the same `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, and `PGPASSWORD` used for resolution:

```sh
sbt "run serve-products 8765"
```

On the Windows lab, after setting up the variables from the README, the equivalent launcher command is:

```powershell
& $javaExecutable @sbtArgs 'run serve-products 8765'
```

Keep the terminal open while editing. Stop the service with Ctrl+C. It binds to `127.0.0.1`, reuses the running JVM, and performs read-only searches over the ready imported release. Startup ensures the database schema and prefix index exist; first-time index creation can take longer. Original RRF data does not need reimporting.

Configure the companion VS Code extension:

```json
{
  "clinicalDsl.rxnorm.searchEnabled": true,
  "clinicalDsl.rxnorm.searchUrl": "http://127.0.0.1:8765",
  "clinicalDsl.rxnorm.release": "2026-10-05",
  "clinicalDsl.rxnorm.defaultProducts": {
    "Tylenol": { "rxcui": "209459", "din": "00559407", "substances": ["acetaminophen"], "default": true },
    "aspirin": { "rxcui": "198471", "din": "02150336" }
  }
}
```

The service's PostgreSQL credentials come from its environment, not from the extension's SecretStorage. Both processes must point to the same database/release. Search can work without RXNSAT; validating manually supplied strength/form qualifiers still requires the matching product-attribute import.

## Catalog prefix search API

```http
GET /products?release=2026-10-05&q=aspi&limit=20
```

This endpoint is available for catalog searches. The editor’s Tab shortcut verifies its configured identifiers through `/canadian-products`.

The service returns `schemaVersion`, `release`, normalized `query`, `items`, and `hasMore`. Each item has string fields `rxcui`, `display`, `tty`, and `release`. Only **SCD/SBD** concepts are returned, including products matched through imported synonyms. RxCUIs remain strings.

Queries use NFKC/whitespace/case normalization and literal prefix matching. `%`, `_`, and backslash in user input are escaped rather than interpreted as SQL wildcards. Prefixes contain 2–100 normalized characters; result limits are 1–20. The database query uses a bounded-prefix index, prepared parameters, and a query timeout. Results are deduplicated by product and sorted deterministically by display and ID. `hasMore` tells the editor that the result set was truncated.

The endpoint accepts no document or patient payload, performs no binding writes, and is separate from final resolution. Missing/unready releases, malformed requests, and unavailable database searches return non-200 JSON errors. Browser origins and nonlocal Host headers are rejected; no CORS permission is provided.

## Persisted selection

Type `ac` or `ace` and press **Tab** to apply the configured Tylenol Extra Strength product, or type `as` or `asp` for aspirin. A brand prefix such as `tyle` also identifies the Tylenol default. Matching uses the configured shortcut and substance search terms. An ambiguous prefix needs more characters. Tab immediately after the colon uses the workspace default marked with `default: true`. The medication name comes from the matched RxNorm ingredients. An existing declaration such as `Medication MorningMedication: ace` takes that name as well, and its linked Plan references follow the rename. A rename that would break a Plan in another file is declined. If the name already exists, the editor uses an available suffix such as `acetaminophen_2`.

For the configured Tylenol Extra Strength tablet and the cached English monograph described below, the editable declaration is

```text
Medication acetaminophen: dose 500 mg route PO frequency 4-6H PRN strength 500 mg
```

Hover over **Product Details** beneath the declaration or click it to see the canonical product name, RxCUI, DIN and release. The editor stores the exact identity and the verified PDF revision in separate machine-readable comments above the declaration. Saving, reopening or sharing the source preserves the selection. A later change to the editor preference applies to future completions.

The bridge includes the stored identity in the exported mention. For the example above it exports

```json
"productBinding": {
  "rxcui": "209459",
  "display": "acetaminophen 500 MG Oral Tablet [Tylenol]",
  "release": "2026-10-05"
}
```

Existing inline `product` and `rxcui` declarations remain readable. If the exact product or configured DIN cannot be verified in the local release and DPD catalog, the default does not complete.

| Request | Schema | Policy |
| --- | --- | --- |
| No mention has a binding | `1` | `exact-v1` |
| At least one mention has a binding and none has a monograph pin | `2` | `explicit-product-v1` |
| At least one mention has a pinned monograph | `3` | `explicit-monograph-v1` |

Mixed requests retain normal name resolution for their unbound mentions. The resolution report remains schema `2` and echoes the original binding. The source declaration and UTF-16 locations are preserved.

In a bound mention, `originalText` is the local Medication name used by the Plan. For a new default it is derived from the verified RxNorm ingredients. Resolution fetches the selected RxCUI directly, checks its release, SCD/SBD type, and exact canonical display name when supplied, and derives ingredients through the existing permitted relationship paths.

| Conflict | Behavior |
| --- | --- |
| An older declaration explicitly pins a different release | The bridge rejects export; a direct resolver request returns a release-clarification result. |
| Saved product name differs from the canonical name for the selected RxCUI | Resolution asks for clarification. Select the product again to accept the current label. |
| Selected ID is absent | `productNotFound`, with no lexical fallback. |
| Selected ID is not an SCD/SBD or is used in an ingredient-only role | `invalidRole`. |
| Explicit strength or form conflict | Existing product validation checks only the selected ID and returns its failure/clarification result. |
| No manual strength/form | The exact product is retained, including a combination product, and ingredient evidence is derived when available. |

An exact RxCUI with its canonical display can carry `strength` alone. Scala reads the unique dose form from that product’s imported `has_dose_form` relationship and verifies the strength against its single ingredient. A conflicting strength, missing form or ambiguous form prevents verification. Name-based product matching still requires both strength and form. An explicit binding does not bypass validation of manually supplied qualifiers and does not set `clinicianConfirmed` to true. Terminology identity is not a clinical suitability or dose-safety assessment.

## Implementation map

| File | Responsibility |
| --- | --- |
| `ProductSearch.scala` | Request/response types, bounds, HTTP handling and service lifecycle. |
| `PostgresStore.scala` | Indexed prefix search and explicit-ID snapshot loading. |
| `db/schema.sql` | Bounded lexical-prefix index over the imported release. |
| `Domain.scala` | ProductBinding type and versioned input validation. |
| `Resolver.scala` | Authoritative bound-product resolution without fallback. |
| `bridge/export-ast.mjs` | Validated Langium export and persisted selection contract. |

Run the usual Scala suite with `sbt test`, and the bridge tests with `LANGIUM_ROOT=/path/to/clinical-dsl-demo node --test bridge/export-ast.test.mjs` after building the companion language package. HTTP tests use synthetic fixtures; database integration requires a separate fixture database. No public terminology API or real patient data is needed for these tests.

## Canadian product selection and monographs

The shipped Tylenol shortcut refers to **TYLENOL EXTRA STRENGTH**, DIN `00559407`. Its catalog presentation provides the strength and route. For this DIN, the dosage passage on page 14 of the July 3, 2024 English monograph gives the source for the editable dose and interval shown above. The passage also specifies the applicable age group, dose range and limits. [Canadian prescribing information](https://pdf.hres.ca/dpd_pm/00076531.PDF#page=14).

| Action | Lookup |
| --- | --- |
| Preview the declaration while typing | After verifying the configured presentation, `GET /monograph-preview?release=…&rxcui=…&din=…` with `X-Aurora-Client: vscode` reads a previously verified local PDF for that DIN. The read-only preview can show a supported regimen without changing the order or starting a download. |
| Apply the configured default with Tab | `GET /canadian-products?release=…&rxcui=…` checks the exact product and finds its configured DIN among the eligible DPD presentations. The result includes canonical RxNorm `ingredientNames`, Canadian `routes` and the verified `strength` for a supported single ingredient. |
| Fill the order | `POST /monograph?release=…&rxcui=…&din=…`, with `X-Aurora-Client: vscode`, verifies the presentation and reads the cached PDF. On first access it looks up the DPD page by drug code, checks the DIN and follows the official document link. |
| Inspect the source | Run **Open Health Canada Product Monograph** with the cursor in the Medication. The signed `/monograph.pdf` URL identifies the confirmed DIN, release, product and checksum. |

The second shipped default is Aspirin Extra Strength, the 500 mg oral tablet (RxCUI `198471`, DIN `02150336`). Page 57 of the November 18, 2026 monograph gives a pain and fever regimen for adults aged 18 and over. Each dose is one or two tablets, up to eight tablets daily. The extractor uses one tablet as the editable starting dose and retains the interval, as-needed condition and limits. The migraine and cardiovascular indications have their own instructions. [Aspirin monograph, page 57](https://pdf.hres.ca/dpd_pm/00086743.PDF#page=57).

```text
Medication aspirin: dose 500 mg route PO frequency 4-6H PRN strength 500 mg
```

New declarations receive every supported field with sufficient evidence. Missing or ambiguous dosage passages leave dose and frequency for the clinician. The editor can still fill the verified catalog route and strength. An edited order retains its existing values. Use the final command to check the edited dose and frequency against the pinned PDF.

The candidate lookup compares all supported active ingredients and strengths, route and dosage form using the ready RxNorm release and DPD snapshot. Branded products also require brand-name evidence. Supported presentations include oral tablets and capsules, selected delayed-release, chewable, disintegrating and effervescent forms, and oral solutions and suspensions. Complex forms, unsupported release durations and unverified salt conversions can yield no candidates. The editor distinguishes this outcome from a Canadian product with no published electronic monograph. Reopen a document with **Open Health Canada Product Monograph** from the command palette while the cursor is in the bound Medication declaration.

### Dose and frequency in the monograph response

An available monograph includes `regimenSuggestions`. Each item has `dose`, `frequency`, the one-based physical PDF `page`, the applicable `context` and the source `evidence`. The response also includes the source URL, PDF checksum, revision when known, and a signed local preview link. The fields come from the dosage passage of that PDF. The catalog strength helps identify the passage. The extractor keeps as-needed qualifiers and interval ranges. Where the source gives a supported dose range for a matching whole tablet, the lower written dose is the editable starting value.

For Aspirin Extra Strength, the extractor can also read the presentation-specific patient leaflet and its adult pain and fever instruction. The professional dosage-section extractor recognizes an explicit immediate-release heading, a general adult age group, and a strength-labelled row for a single-ingredient oral tablet or capsule. The row must give an amount and an hourly or once-daily schedule. Tables, weight-based dosing, modified-release products, unrecognized layouts and conflicting instructions produce an empty suggestions list. The cached PDF remains available for the clinician to consult. Product resolution verifies the terminology binding. It does not assess the clinical suitability of an edited schedule.

### Validating manual edits

Langium and the final Scala resolver use the same rule extracted from the same PDF. The rule contains inclusive mass and hourly interval bounds, the as-needed condition and any supported single-dose and daily maximum. When the passage lists discrete tablet counts, `allowedDosesMg` preserves those choices. For the aspirin example this permits 500 mg and 1000 mg per dose and rejects 750 mg. Equivalent mass units are converted before comparison. Fixed or narrower intervals qualify when they remain inside the source range and preserve its as-needed condition. A fixed schedule is also checked against the 24-hour limit if the passage supplies one. With PRN the report retains the daily ceiling for review because actual administration times are unknown.

The local editor posts JSON to `/validate-regimen` with `X-Aurora-Client: vscode` and `Content-Type: application/json`. It supplies `release`, `rxcui`, `din`, `sha256` and the fields being checked (`dose` with `amount` and `unit`, and/or `frequency`). The response contains a status (`valid`, `invalid` or `unverified`), field-specific `issues` and a source page when available. Validation uses the locally verified cache and sends no patient information.

For a final check from the command line, run

```sh
sbt "run resolve order.json result.json --require-monograph"
```

A pinned mention uses AST schema `3`, policy `explicit-monograph-v1` and `monographSource` containing its DIN and PDF checksum. The ordinary resolver also checks all supplied pins. The strict flag requires verifiable source evidence for every order. A failed monograph check writes the report and exits with an error. The report keeps the RxNorm product match and the monograph verdict as separate fields so an identified product can still have dose or frequency errors.

### Keeping documents on a tester’s computer

The shared list in `src/main/resources/monographs.tsv` records the DPD drug code, DIN, verified English PDF URL, revision date, SHA-256 and product name. Add a verified entry to distribute a presentation to other installations on their next bootstrap. If the product page is temporarily unreachable on first use during setup, the installer can retrieve the previously verified document from its official PDF URL and requires an exact checksum match. It reports when it uses this fallback. An explicit withdrawal on the DPD page takes precedence. Each tester keeps their additional selections locally. The service and bootstrap use the same Scala checkout as their working directory. Inside the managed Docker runtime the cache is `/workspace/repos/scala-testing-lab/data/monographs/`.

The `documents/` directory contains one PDF per SHA-256 checksum. The `products/` directory records the DIN-to-document association, including source URL and revision when available. Bootstrap checks the shared list and this machine’s previous selections for updated DPD links. A change creates a new active association and keeps earlier PDFs on disk. A network failure with a previously verified local PDF emits a warning and retains that copy. A failed first download reports the DIN and a retry command. If Health Canada explicitly lists no electronic monograph, the product is marked accordingly. Git tracks the shared index and ignores the machine’s downloaded files.

# Offline meal catalog

The phone build includes an already generated SQLite asset. Gradle builds need no food exports or network access for this step. The app expands the database into private, backup-excluded storage on first use. Sources and licence notices are available under **Sources** in the [meal review](meal-photos.md) and in [the bundled credits](../../Common/src/mobile/assets/foods/meal-sources.txt).

## Rebuilding the asset

Use Python 3, openpyxl and SQLite with FTS5. Put the original export bytes under the following short filenames in one directory. The [hash manifest](../../tools/foods/meal-sources.txt) pins the inputs. The BLS download link is generated on request and the Norwegian endpoint changes over time. An updated export requires checking the columns, units, terms of use and hash before rebuilding.

| File | Export |
| --- | --- |
| us | [USDA SR Legacy, April 2018](https://fdc.nal.usda.gov/fdc-datasets/FoodData_Central_sr_legacy_food_csv_2018-04.zip) |
| us2 | [USDA Foundation, December 2025](https://fdc.nal.usda.gov/fdc-datasets/FoodData_Central_foundation_food_csv_2025-12-18.zip) |
| us3 | [USDA FNDDS 2019–2020](https://fdc.nal.usda.gov/fdc-datasets/FoodData_Central_survey_food_csv_2022-10-28.zip) |
| fr | [Anses Ciqual 2025, English](https://zenodo.org/records/17550133/files/Table%20Ciqual%202025_ENG_2025_11_03.xlsx?download=1) |
| bls | [BLS 4.0, German ZIP](https://blsdb.de/download) |
| cofid | [UK CoFID 2021](https://assets.publishing.service.gov.uk/media/60538b91e90e07527df82ae4/McCance_Widdowsons_Composition_of_Foods_Integrated_Dataset_2021..xlsx) |
| nor | [Norwegian Food Safety Authority, Matvaretabellen 2026](https://www.matvaretabellen.no/api/en/foods.json) |
| mext | [MEXT 2023 supplement, corrected edition](https://www.mext.go.jp/content/20260327-mxt_kagsei-mext-000029402_02.xlsx) |

Run `python3 tools/foods/build_meal_catalog.py /path/to/exports` from the repository root. This replaces the compressed catalog. Bump the installed filename in MealCatalog when publishing a changed asset so existing installations pick it up. Run MealPipelineTests against the generated file.

## Interpretation

Each reference has a source and original code. The generator retains records with all four numerical values per 100 g and skips unknown or trace amounts. It subtracts dietary fibre once from USDA carbohydrate by difference. The other tables supply available carbohydrate directly. National analytical conventions still differ. For example, UK CoFID reports carbohydrate in monosaccharide equivalents and Japan's selected available carbohydrate field uses mass. The values are estimates even for a correct food match.

Use the reference in the specified preparation for portion arithmetic. The yields table records mass multipliers for boiled macaroni and white rice from the [MEXT cooking conditions, pp. 39–40](https://www.mext.go.jp/content/20201225-mxt_kagsei-mext_01110_011.pdf). These are preparation-specific reference values. A dry weight uses the dry nutrient record directly.

Names, common aliases and translated staple names map to source rows. SQLite uses an exact index and FTS5, with a local FTS4 index on platforms without FTS5. An available [ML Kit embedding model](https://developers.google.com/ml-kit/genai/embedding/android) can rerank the first four text candidates using cosine similarity. This preview feature is optional. Lookup never downloads an embedding model, and a fuzzy suggestion requires review.

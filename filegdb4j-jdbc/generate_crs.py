"""Regenerate the offline 2D EPSG catalogue from the installed PROJ data via GDAL."""
from osgeo import gdal, osr
from pathlib import Path
import sqlite3

base = Path(__file__).resolve().parent / "src/main/resources"
folder = base / "ch/so/agi/filegdb/jdbc"
osr.UseExceptions()
db_path = next(p for p in (Path(p) / "proj.db" for p in osr.GetPROJSearchPaths()) if p.is_file())
db = sqlite3.connect(db_path.as_uri() + "?mode=ro", uri=True)
version = dict(db.execute("select key,value from metadata"))
codes = db.execute("""select code from crs_view where auth_name='EPSG' and deprecated=0
                      and type in ('geographic 2D','projected') order by cast(code as integer)""")
count = 0
with (folder / "epsg.tsv").open("w", encoding="utf-8", newline="\n") as out:
    for code, in codes:
        if (folder / f"{code}.wkt").exists():
            continue
        try:
            crs = osr.SpatialReference()
            crs.ImportFromEPSG(int(code))
            if crs.GetAxesCount() != 2:
                continue
            wkt = crs.ExportToWkt(["FORMAT=WKT1_ESRI"])
            if not wkt.startswith(("PROJCS[", "GEOGCS[")) or any(c in wkt for c in "\t\r\n"):
                continue
            check = osr.SpatialReference()
            check.ImportFromWkt(wkt)
            for ref in (crs, check):
                ref.SetAxisMappingStrategy(osr.OAMS_TRADITIONAL_GIS_ORDER)
            if not crs.IsSame(check, ["CRITERION=EQUIVALENT_EXCEPT_AXIS_ORDER_GEOGCRS"]):
                continue
            out.write(f"{code}\t{wkt}\n")
            count += 1
        except RuntimeError:
            continue
(base / "META-INF/EPSG-NOTICE").write_text(
    f"Based on IOGP's EPSG Geodetic Parameter Dataset {version['EPSG.VERSION']} "
    f"({version['EPSG.DATE']}). Source: https://epsg.org/\n"
    "Terms of use: https://epsg.org/terms-of-use.html\n"
    f"Selected horizontal coordinate reference systems from PROJ {version['PROJ.VERSION']} "
    f"converted to Esri WKT1 with GDAL {gdal.VersionInfo('RELEASE_NAME')}.\n"
    "See PROJ-COPYING. This subset is not an official EPSG distribution.\n", encoding="utf-8")
print(count, "additional CRS definitions")

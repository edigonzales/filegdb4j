from osgeo import ogr, gdal
import sys
gdal.UseExceptions()
path=sys.argv[1]
if len(sys.argv)==2:
    ds=ogr.GetDriverByName("OpenFileGDB").CreateDataSource(path)
    layer=ds.CreateLayer("numbers",geom_type=ogr.wkbNone,options=["TARGET_ARCGIS_VERSION=ARCGIS_PRO_3_2_OR_LATER"])
    layer.CreateField(ogr.FieldDefn("num",ogr.OFTInteger64))
    for i in range(2200):
        row=ogr.Feature(layer.GetLayerDefn())
        row.SetField("num",9007199254740993+i)
        layer.CreateFeature(row)
    row=layer=ds=None
    ds=ogr.Open(path,1)
    ds.ExecuteSQL("CREATE INDEX num_idx ON numbers(num)")
    ds=None
else:
    ds=ogr.Open(path)
    layer=ds.GetLayerByName(sys.argv[2])
    layer.SetAttributeFilter(sys.argv[3])
    ids=sorted(row.GetFID() for row in layer)
    assert ids==[int(i) for i in sys.argv[4:]],ids

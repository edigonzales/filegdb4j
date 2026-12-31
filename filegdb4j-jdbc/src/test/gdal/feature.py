"""Build and inspect an independent LV95 polygon with editor-maintained fields."""
import sys
from osgeo import gdal, ogr, osr
gdal.UseExceptions()
ogr.UseExceptions()
mode,path=sys.argv[1:]
if mode=="create":
    sr=osr.SpatialReference()
    sr.ImportFromEPSG(2056)
    ds=ogr.GetDriverByName("OpenFileGDB").CreateDataSource(path)
    layer=ds.CreateLayer("properties",sr,ogr.wkbPolygon,options=[
        "TARGET_ARCGIS_VERSION=ARCGIS_PRO_3_2_OR_LATER","CREATE_SHAPE_AREA_AND_LENGTH_FIELDS=YES"])
    layer.CreateField(ogr.FieldDefn("identifier",ogr.OFTInteger64))
    item=ogr.Feature(layer.GetLayerDefn())
    item.SetField("identifier",9007199254740993)
    item.SetGeometry(ogr.CreateGeometryFromWkt("POLYGON ((0 0,0 10,20 10,20 0,0 0))"))
    layer.CreateFeature(item)
    item=layer=ds=None
    ds=ogr.Open(path,1)
    ds.ExecuteSQL("CREATE INDEX ix_prop ON properties(identifier)")
elif mode=="crs":
    ds=ogr.Open(path)
    assert ds.GetLayerByName("bad") is None
    for code in (32632,2154):
        sr=ds.GetLayerByName("site"+str(code)).GetSpatialRef()
        expected=osr.SpatialReference()
        expected.ImportFromEPSG(code)
        expected.SetAxisMappingStrategy(osr.OAMS_TRADITIONAL_GIS_ORDER)
        assert sr.IsSame(expected),sr.ExportToWkt()
elif mode=="rings":
    ds=ogr.Open(path,1)
    layer=ds.GetLayerByName("plots")
    item=layer.GetFeature(1)
    assert item.GetField("T_RingOrder")==23
    assert item.GetField("T_RingOrder_") is not None
    assert abs(item.GetGeometryRef().GetArea()-64)<1e-6
    item.SetField("T_RingOrder",25)
    layer.SetFeature(item)
    item=layer=ds=None
elif mode=="change":
    ds=ogr.Open(path,1)
    layer=ds.GetLayerByName("parcels")
    item=layer.GetFeature(1)
    assert item.GetField("Shape_Area")==197
    item.SetField("Shape_Area",198)
    layer.SetFeature(item)
    item=layer=ds=None
else:
    ds=ogr.Open(path)
    layer=ds.GetLayerByName("properties")
    item=layer.GetFeature(1)
    assert item.GetField("identifier")==9007199254740995
    assert abs(item.GetField("Shape_Length")-70)<1e-6
    assert abs(item.GetField("Shape_Area")-250)<1e-6
    layer.SetSpatialFilterRect(23,4,24,5)
    assert layer.GetFeatureCount()==1
    layer.SetSpatialFilterRect(26,4,27,5)
    assert layer.GetFeatureCount()==0

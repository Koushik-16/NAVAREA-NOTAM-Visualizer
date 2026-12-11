<?xml version="1.0" encoding="UTF-8"?>
<StyledLayerDescriptor version="1.0.0"
    xmlns="http://www.opengis.net/sld" xmlns:ogc="http://www.opengis.net/ogc"
    xmlns:xlink="http://www.w3.org/1999/xlink" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
    xsi:schemaLocation="http://www.opengis.net/sld http://schemas.opengis.net/sld/1.0.0/StyledLayerDescriptor.xsd">
  <NamedLayer>
    <Name>warning_severity</Name>
    <UserStyle>
      <Title>Warning areas by severity</Title>
      <FeatureTypeStyle>
        <Rule>
          <Name>critical-shape</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>CRITICAL</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsNotEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsNotEqualTo>
          </ogc:And></ogc:Filter>
          <PolygonSymbolizer>
            <Fill><CssParameter name="fill">#e5484d</CssParameter><CssParameter name="fill-opacity">0.21</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#0b1520</CssParameter><CssParameter name="stroke-width">4</CssParameter><CssParameter name="stroke-opacity">0.55</CssParameter></Stroke>
          </PolygonSymbolizer>
          <LineSymbolizer>
            <Stroke><CssParameter name="stroke">#e5484d</CssParameter><CssParameter name="stroke-width">2</CssParameter></Stroke>
          </LineSymbolizer>
        </Rule>
        <Rule>
          <Name>high-shape</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>HIGH</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsNotEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsNotEqualTo>
          </ogc:And></ogc:Filter>
          <PolygonSymbolizer>
            <Fill><CssParameter name="fill">#f5820b</CssParameter><CssParameter name="fill-opacity">0.188</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#0b1520</CssParameter><CssParameter name="stroke-width">4</CssParameter><CssParameter name="stroke-opacity">0.55</CssParameter></Stroke>
          </PolygonSymbolizer>
          <LineSymbolizer>
            <Stroke><CssParameter name="stroke">#f5820b</CssParameter><CssParameter name="stroke-width">2</CssParameter></Stroke>
          </LineSymbolizer>
        </Rule>
        <Rule>
          <Name>medium-shape</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>MEDIUM</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsNotEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsNotEqualTo>
          </ogc:And></ogc:Filter>
          <PolygonSymbolizer>
            <Fill><CssParameter name="fill">#f2c94c</CssParameter><CssParameter name="fill-opacity">0.165</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#0b1520</CssParameter><CssParameter name="stroke-width">4</CssParameter><CssParameter name="stroke-opacity">0.55</CssParameter></Stroke>
          </PolygonSymbolizer>
          <LineSymbolizer>
            <Stroke><CssParameter name="stroke">#f2c94c</CssParameter><CssParameter name="stroke-width">1.5</CssParameter></Stroke>
          </LineSymbolizer>
        </Rule>
        <Rule>
          <Name>low-shape</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>LOW</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsNotEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsNotEqualTo>
          </ogc:And></ogc:Filter>
          <PolygonSymbolizer>
            <Fill><CssParameter name="fill">#35b6c9</CssParameter><CssParameter name="fill-opacity">0.15</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#0b1520</CssParameter><CssParameter name="stroke-width">4</CssParameter><CssParameter name="stroke-opacity">0.55</CssParameter></Stroke>
          </PolygonSymbolizer>
          <LineSymbolizer>
            <Stroke><CssParameter name="stroke">#35b6c9</CssParameter><CssParameter name="stroke-width">1.5</CssParameter></Stroke>
          </LineSymbolizer>
        </Rule>
        <Rule>
          <Name>info-shape</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>INFO</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsNotEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsNotEqualTo>
          </ogc:And></ogc:Filter>
          <PolygonSymbolizer>
            <Fill><CssParameter name="fill">#8aa0b8</CssParameter><CssParameter name="fill-opacity">0.135</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#0b1520</CssParameter><CssParameter name="stroke-width">4</CssParameter><CssParameter name="stroke-opacity">0.55</CssParameter></Stroke>
          </PolygonSymbolizer>
          <LineSymbolizer>
            <Stroke><CssParameter name="stroke">#8aa0b8</CssParameter><CssParameter name="stroke-width">1.5</CssParameter></Stroke>
          </LineSymbolizer>
        </Rule>

        <Rule>
          <Name>critical-point</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>CRITICAL</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsEqualTo>
          </ogc:And></ogc:Filter>
          <PointSymbolizer><Graphic><Mark><WellKnownName>circle</WellKnownName>
            <Fill><CssParameter name="fill">#e5484d</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#ffffff</CssParameter><CssParameter name="stroke-width">1</CssParameter></Stroke>
          </Mark><Size>10</Size></Graphic></PointSymbolizer>
        </Rule>
        <Rule>
          <Name>high-point</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>HIGH</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsEqualTo>
          </ogc:And></ogc:Filter>
          <PointSymbolizer><Graphic><Mark><WellKnownName>circle</WellKnownName>
            <Fill><CssParameter name="fill">#f5820b</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#ffffff</CssParameter><CssParameter name="stroke-width">1</CssParameter></Stroke>
          </Mark><Size>9</Size></Graphic></PointSymbolizer>
        </Rule>
        <Rule>
          <Name>medium-point</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>MEDIUM</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsEqualTo>
          </ogc:And></ogc:Filter>
          <PointSymbolizer><Graphic><Mark><WellKnownName>circle</WellKnownName>
            <Fill><CssParameter name="fill">#f2c94c</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#ffffff</CssParameter><CssParameter name="stroke-width">1</CssParameter></Stroke>
          </Mark><Size>8</Size></Graphic></PointSymbolizer>
        </Rule>
        <Rule>
          <Name>low-point</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>LOW</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsEqualTo>
          </ogc:And></ogc:Filter>
          <PointSymbolizer><Graphic><Mark><WellKnownName>circle</WellKnownName>
            <Fill><CssParameter name="fill">#35b6c9</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#ffffff</CssParameter><CssParameter name="stroke-width">1</CssParameter></Stroke>
          </Mark><Size>7</Size></Graphic></PointSymbolizer>
        </Rule>
        <Rule>
          <Name>info-point</Name>
          <ogc:Filter><ogc:And>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>severity</ogc:PropertyName><ogc:Literal>INFO</ogc:Literal></ogc:PropertyIsEqualTo>
            <ogc:PropertyIsEqualTo><ogc:PropertyName>shape</ogc:PropertyName><ogc:Literal>POINT</ogc:Literal></ogc:PropertyIsEqualTo>
          </ogc:And></ogc:Filter>
          <PointSymbolizer><Graphic><Mark><WellKnownName>circle</WellKnownName>
            <Fill><CssParameter name="fill">#8aa0b8</CssParameter></Fill>
            <Stroke><CssParameter name="stroke">#ffffff</CssParameter><CssParameter name="stroke-width">1</CssParameter></Stroke>
          </Mark><Size>6</Size></Graphic></PointSymbolizer>
        </Rule>
        <!-- Large areas first and points last, so smaller areas inside or across bigger ones stay visible. -->
        <VendorOption name="sortBy">draw_size D</VendorOption>
      </FeatureTypeStyle>
    </UserStyle>
  </NamedLayer>
</StyledLayerDescriptor>

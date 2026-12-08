/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.solr.schema;

import static java.math.RoundingMode.CEILING;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.LatLonDocValuesField;
import org.apache.lucene.document.LatLonPoint;
import org.apache.lucene.geo.Component2D;
import org.apache.lucene.geo.GeoEncodingUtils;
import org.apache.lucene.geo.GeoUtils;
import org.apache.lucene.geo.LatLonGeometry;
import org.apache.lucene.geo.Polygon;
import org.apache.lucene.geo.SimpleWKTShapeParser;
import org.apache.lucene.index.DocValues;
import org.apache.lucene.index.IndexableField;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PointValues;
import org.apache.lucene.queries.function.ValueSource;
import org.apache.lucene.search.ConstantScoreWeight;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.DoubleValues;
import org.apache.lucene.search.DoubleValuesSource;
import org.apache.lucene.search.Explanation;
import org.apache.lucene.search.FieldComparator;
import org.apache.lucene.search.FieldComparatorSource;
import org.apache.lucene.search.IndexOrDocValuesQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.LeafFieldComparator;
import org.apache.lucene.search.PointRangeQuery;
import org.apache.lucene.search.Pruning;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.ScorerSupplier;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.Weight;
import org.apache.lucene.util.NumericUtils;
import org.apache.lucene.spatial.SpatialStrategy;
import org.apache.lucene.spatial.query.SpatialArgs;
import org.apache.lucene.spatial.query.SpatialOperation;
import org.apache.lucene.spatial.query.UnsupportedSpatialOperation;
import org.apache.solr.common.SolrException;
import org.locationtech.spatial4j.context.SpatialContext;
import org.locationtech.spatial4j.distance.DistanceUtils;
import org.locationtech.spatial4j.io.WKTWriter;
import org.locationtech.spatial4j.shape.Circle;
import org.locationtech.spatial4j.shape.Point;
import org.locationtech.spatial4j.shape.Rectangle;
import org.locationtech.spatial4j.shape.Shape;

/**
 * A spatial implementation based on Lucene's {@link LatLonPoint} and {@link LatLonDocValuesField}.
 * The first is based on Lucene's "Points" API, which is a BKD Index. This field type is strictly
 * limited to coordinates in lat/lon decimal degrees. The accuracy is about a centimeter (1.042cm).
 */
public class LatLonPointSpatialField
    extends AbstractSpatialFieldType<LatLonPointSpatialField.LatLonPointSpatialStrategy>
    implements SchemaAware {
  private IndexSchema schema;

  @Override
  protected void checkSupportsDocValues() { // we support DocValues
  }

  @Override
  protected boolean enableDocValuesByDefault() {
    return true;
  }

  @Override
  public void inform(IndexSchema schema) {
    this.schema = schema;
  }

  @Override
  protected LatLonPointSpatialStrategy newSpatialStrategy(String fieldName) {
    SchemaField schemaField =
        schema.getField(fieldName); // TODO change AbstractSpatialFieldType so we get schemaField?
    return new LatLonPointSpatialStrategy(
        ctx, fieldName, schemaField.indexed(), schemaField.hasDocValues());
  }

  @Override
  public String toExternal(IndexableField f) {
    if (f.numericValue() != null) {
      return decodeDocValueToString(f.numericValue().longValue());
    }
    return super.toExternal(f);
  }

  /**
   * Decodes the docValues number into latitude and longitude components, formatting as "lat,lon".
   * The encoding is governed by {@code LatLonDocValuesField}. The decimal output representation is
   * reflective of the available precision.
   *
   * @param value Non-null; stored location field data
   * @return Non-null; "lat, lon"
   */
  public static String decodeDocValueToString(long value) {
    final double latDouble = GeoEncodingUtils.decodeLatitude((int) (value >> 32));
    final double lonDouble = GeoEncodingUtils.decodeLongitude((int) (value & 0xFFFFFFFFL));
    // This # decimal places gets us close to our available precision to 1.40cm; we have a test for
    // it. CEILING round-trips (decode then re-encode then decode to get identical results). Others
    // did not. It also reverses the "floor" that occurred when we encoded.
    final int DECIMAL_PLACES = 7;
    final RoundingMode ROUND_MODE = CEILING;
    BigDecimal latitudeDecoded = BigDecimal.valueOf(latDouble).setScale(DECIMAL_PLACES, ROUND_MODE);
    BigDecimal longitudeDecoded =
        BigDecimal.valueOf(lonDouble).setScale(DECIMAL_PLACES, ROUND_MODE);
    return latitudeDecoded.stripTrailingZeros().toPlainString()
        + ","
        + longitudeDecoded.stripTrailingZeros().toPlainString();
    // return ((float)latDouble) + "," + ((float)lonDouble);  crude but not quite as accurate
  }

  // TODO move to Lucene-spatial-extras once LatLonPoint & LatLonDocValuesField moves out of sandbox
  public static class LatLonPointSpatialStrategy extends SpatialStrategy {

    private final boolean indexed; // for query/filter
    private final boolean docValues; // for sort. Can be used to query/filter.

    public LatLonPointSpatialStrategy(
        SpatialContext ctx, String fieldName, boolean indexed, boolean docValues) {
      super(ctx, fieldName);
      if (!ctx.isGeo()) {
        throw new IllegalArgumentException("ctx must be geo=true: " + ctx);
      }
      this.indexed = indexed;
      this.docValues = docValues;
    }

    @Override
    public Field[] createIndexableFields(Shape shape) {
      if (!(shape instanceof Point point)) {
        throw new SolrException(
            SolrException.ErrorCode.BAD_REQUEST,
            getClass().getSimpleName() + " only supports indexing points; got: " + shape);
      }

      int fieldsLen = (indexed ? 1 : 0) + (docValues ? 1 : 0);
      Field[] fields = new Field[fieldsLen];
      int fieldsIdx = 0;
      if (indexed) {
        fields[fieldsIdx++] = new LatLonPoint(getFieldName(), point.getY(), point.getX());
      }
      if (docValues) {
        fields[fieldsIdx++] = new LatLonDocValuesField(getFieldName(), point.getY(), point.getX());
      }
      return fields;
    }

    @Override
    @SuppressWarnings(
        "ReferenceEquality") // SpatialOperation constants are singletons; identity check is
    // intentional
    public Query makeQuery(SpatialArgs args) {
      if (args.getOperation() != SpatialOperation.Intersects) {
        throw new UnsupportedSpatialOperation(args.getOperation());
      }
      Shape shape = args.getShape();
      if (indexed && docValues) {
        return new IndexOrDocValuesQuery(makeQueryFromIndex(shape), makeQueryFromDocValues(shape));
      } else if (indexed) {
        return makeQueryFromIndex(shape);
      } else if (docValues) {
        return makeQueryFromDocValues(shape);
      } else {
        throw new SolrException(
            SolrException.ErrorCode.BAD_REQUEST,
            getFieldName() + " needs indexed (preferred) or docValues to support search");
      }
    }

    // Uses LatLonPoint
    protected Query makeQueryFromIndex(Shape shape) {
      // note: latitude then longitude order for LLP's methods
      if (shape instanceof Circle circle) {
        double lat = circle.getCenter().getY();
        double lon = circle.getCenter().getX();
        double radiusMeters = circle.getRadius() * DistanceUtils.DEG_TO_KM * 1000;
        Query q = LatLonPoint.newDistanceQuery(getFieldName(), lat, lon, radiusMeters);
        return CountableLatLonQuery.forDistance(getFieldName(), q, lat, lon, radiusMeters);
      } else if (shape instanceof Rectangle rect) {
        Query q =
            LatLonPoint.newBoxQuery(
                getFieldName(), rect.getMinY(), rect.getMaxY(), rect.getMinX(), rect.getMaxX());
        return CountableLatLonQuery.forBox(getFieldName(), q);
      } else if (shape instanceof Point point) {
        double lat = point.getY();
        double lon = point.getX();
        Query q = LatLonPoint.newDistanceQuery(getFieldName(), lat, lon, 0);
        return CountableLatLonQuery.forDistance(getFieldName(), q, lat, lon, 0);
      }
      Polygon[] polygons = polygonsFromShape(shape);
      if (polygons != null) {
        Query q = LatLonPoint.newPolygonQuery(getFieldName(), polygons);
        return CountableLatLonQuery.forPolygons(getFieldName(), q, polygons);
      }
      throw new UnsupportedOperationException(
          "Shape " + shape.getClass() + " is not supported by " + getClass());
    }

    // Uses DocValuesField  (otherwise identical to above)
    protected Query makeQueryFromDocValues(Shape shape) {
      // note: latitude then longitude order for LLP's methods
      if (shape instanceof Circle circle) {
        double radiusMeters = circle.getRadius() * DistanceUtils.DEG_TO_KM * 1000;
        return LatLonDocValuesField.newSlowDistanceQuery(
            getFieldName(), circle.getCenter().getY(), circle.getCenter().getX(), radiusMeters);
      } else if (shape instanceof Rectangle rect) {
        return LatLonDocValuesField.newSlowBoxQuery(
            getFieldName(), rect.getMinY(), rect.getMaxY(), rect.getMinX(), rect.getMaxX());
      } else if (shape instanceof Point point) {
        return LatLonDocValuesField.newSlowDistanceQuery(
            getFieldName(), point.getY(), point.getX(), 0);
      }
      Polygon[] polygons = polygonsFromShape(shape);
      if (polygons != null) {
        return LatLonDocValuesField.newSlowPolygonQuery(getFieldName(), polygons);
      }
      throw new UnsupportedOperationException(
          "Shape " + shape.getClass() + " is not supported by " + getClass());
    }

    /**
     * Turns a Spatial4j / JTS polygon into Lucene {@link Polygon}s via WKT. Circles, boxes and
     * points are handled above; this covers Intersects(POLYGON(...)) from Solr spatial queries.
     */
    private static Polygon[] polygonsFromShape(Shape shape) {
      try {
        String wkt = new WKTWriter().toString(shape);
        Object parsed = SimpleWKTShapeParser.parse(wkt);
        if (parsed instanceof Polygon polygon) {
          return new Polygon[] {polygon};
        }
        if (parsed instanceof Polygon[] polygons) {
          return polygons;
        }
        if (parsed instanceof LatLonGeometry[] geometries) {
          // MultiPolygon and similar: keep only polygon members
          int n = 0;
          for (LatLonGeometry g : geometries) {
            if (g instanceof Polygon) n++;
          }
          if (n == 0) return null;
          Polygon[] out = new Polygon[n];
          int i = 0;
          for (LatLonGeometry g : geometries) {
            if (g instanceof Polygon p) out[i++] = p;
          }
          return out;
        }
        return null;
      } catch (Exception e) {
        throw new UnsupportedOperationException(
            "Shape " + shape.getClass() + " is not supported by " + LatLonPointSpatialStrategy.class,
            e);
      }
    }

    @Override
    public DoubleValuesSource makeDistanceValueSource(Point queryPoint, double multiplier) {
      if (!docValues) {
        throw new SolrException(
            SolrException.ErrorCode.BAD_REQUEST,
            getFieldName() + " must have docValues enabled to support this feature");
      }
      // Internally, the distance from LatLonPointSortField/Comparator is in meters. So we must also
      // go from meters to degrees, which is what Lucene spatial-extras is oriented around.
      return new DistanceSortValueSource(
          getFieldName(), queryPoint, DistanceUtils.KM_TO_DEG / 1000.0 * multiplier);
    }

    /**
     * A {@link ValueSource} based around {@code LatLonDocValuesField#newDistanceSort(String,
     * double, double)}.
     */
    private static class DistanceSortValueSource extends DoubleValuesSource {
      private final String fieldName;
      private final Point queryPoint;
      private final double multiplier;

      DistanceSortValueSource(String fieldName, Point queryPoint, double multiplier) {
        this.fieldName = fieldName;
        this.queryPoint = queryPoint;
        this.multiplier = multiplier;
      }

      @Override
      public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DistanceSortValueSource that)) return false;
        return Double.compare(that.multiplier, multiplier) == 0
            && Objects.equals(fieldName, that.fieldName)
            && Objects.equals(queryPoint, that.queryPoint);
      }

      @Override
      public int hashCode() {
        return Objects.hash(fieldName, queryPoint, multiplier);
      }

      @Override
      public DoubleValues getValues(LeafReaderContext ctx, DoubleValues scores) throws IOException {
        return new DoubleValues() {

          @SuppressWarnings("unchecked")
          final FieldComparator<Double> comparator =
              (FieldComparator<Double>) getSortField(false).getComparator(1, Pruning.NONE);

          final LeafFieldComparator leafComparator = comparator.getLeafComparator(ctx);
          final double mult = multiplier; // so it's a local field

          double value = Double.POSITIVE_INFINITY;

          @Override
          public double doubleValue() throws IOException {
            return value;
          }

          @Override
          public boolean advanceExact(int doc) throws IOException {
            leafComparator.copy(0, doc);
            value = comparator.value(0) * mult;
            return true;
          }
        };
      }

      @Override
      public boolean needsScores() {
        return false;
      }

      @Override
      public boolean isCacheable(LeafReaderContext ctx) {
        return DocValues.isCacheable(ctx, fieldName);
      }

      @Override
      public DoubleValuesSource rewrite(IndexSearcher searcher) throws IOException {
        return this;
      }

      @Override
      public String toString() {
        return "distSort(" + fieldName + ", " + queryPoint + ", mult:" + multiplier + ")";
      }

      @Override
      public SortField getSortField(boolean reverse) {
        SortField distanceSortAsc =
            LatLonDocValuesField.newDistanceSort(fieldName, queryPoint.getY(), queryPoint.getX());
        // If only we could call sortField.setReverse(), we would.  So instead we create a SortField
        // using a reverse boolean constructor.  The FieldComparatorSource is always ascending.
        if (reverse) {
          return new SortField(
              distanceSortAsc.getField(),
              new DistanceFieldComparatorSource(distanceSortAsc, queryPoint),
              true);
        }
        return distanceSortAsc;
      }

      // to implement equals & hashCode on info that isn't in SortField -- just the queryPoint
      private static class DistanceFieldComparatorSource extends FieldComparatorSource {
        private final SortField distanceSortAsc;
        private final Point queryPoint;

        DistanceFieldComparatorSource(SortField distanceSortAsc, Point queryPoint) {
          this.distanceSortAsc = distanceSortAsc;
          this.queryPoint = queryPoint;
        }

        @Override
        public FieldComparator<?> newComparator(
            String fieldName,
            int numHits,
            Pruning pruning,
            boolean reversed) { // 'reversed' is an FYI.  It's implemented by the caller chain.
          return distanceSortAsc.getComparator(numHits, pruning);
        }

        @Override
        public boolean equals(Object o) {
          if (!(o instanceof DistanceFieldComparatorSource)) return false;
          var that = (DistanceFieldComparatorSource) o;
          return Objects.equals(queryPoint, that.queryPoint);
        }

        @Override
        public int hashCode() {
          return Objects.hashCode(queryPoint);
        }
      }
    }
  }

  /**
   * Wraps a Lucene {@link LatLonPoint} index query (box, distance, or polygon) to provide an exact
   * {@link Weight#count(LeafReaderContext)} via {@link PointValues.PointTree} on single-valued
   * segments without deletions. Interior BKD subtrees contribute {@code tree.size()} in O(1)
   * without decoding doc IDs or allocating a bitset; only boundary leaves are evaluated.
   */
  private static final class CountableLatLonQuery extends Query {
    private interface Matcher {
      PointValues.Relation relate(byte[] minPacked, byte[] maxPacked);

      boolean matches(byte[] packed);
    }

    private final String field;
    private final Query inner;
    private final Matcher matcher;

    private CountableLatLonQuery(String field, Query inner, Matcher matcher) {
      this.field = field;
      this.inner = inner;
      this.matcher = matcher;
    }

    static Query forBox(String field, Query q) {
      if (!(q instanceof PointRangeQuery pr)
          || pr.getNumDims() != 2
          || pr.getBytesPerDim() != Integer.BYTES) {
        return q;
      }
      final int minLat = NumericUtils.sortableBytesToInt(pr.getLowerPoint(), 0);
      final int minLon = NumericUtils.sortableBytesToInt(pr.getLowerPoint(), 4);
      final int maxLat = NumericUtils.sortableBytesToInt(pr.getUpperPoint(), 0);
      final int maxLon = NumericUtils.sortableBytesToInt(pr.getUpperPoint(), 4);
      return new CountableLatLonQuery(
          field,
          q,
          new Matcher() {
            @Override
            public PointValues.Relation relate(byte[] minPacked, byte[] maxPacked) {
              int cMinLat = NumericUtils.sortableBytesToInt(minPacked, 0);
              int cMaxLat = NumericUtils.sortableBytesToInt(maxPacked, 0);
              if (cMinLat > maxLat || cMaxLat < minLat) {
                return PointValues.Relation.CELL_OUTSIDE_QUERY;
              }
              int cMinLon = NumericUtils.sortableBytesToInt(minPacked, 4);
              int cMaxLon = NumericUtils.sortableBytesToInt(maxPacked, 4);
              if (cMinLon > maxLon || cMaxLon < minLon) {
                return PointValues.Relation.CELL_OUTSIDE_QUERY;
              }
              if (cMinLat >= minLat && cMaxLat <= maxLat && cMinLon >= minLon && cMaxLon <= maxLon) {
                return PointValues.Relation.CELL_INSIDE_QUERY;
              }
              return PointValues.Relation.CELL_CROSSES_QUERY;
            }

            @Override
            public boolean matches(byte[] packed) {
              int lat = NumericUtils.sortableBytesToInt(packed, 0);
              if (lat < minLat || lat > maxLat) return false;
              int lon = NumericUtils.sortableBytesToInt(packed, 4);
              return lon >= minLon && lon <= maxLon;
            }
          });
    }

    static Query forDistance(
        String field, Query q, double latitude, double longitude, double radiusMeters) {
      if (!q.getClass().getSimpleName().equals("LatLonPointDistanceQuery")
          || !Double.isFinite(latitude)
          || !Double.isFinite(longitude)
          || !Double.isFinite(radiusMeters)
          || radiusMeters < 0) {
        return q;
      }
      org.apache.lucene.geo.Rectangle box =
          org.apache.lucene.geo.Rectangle.fromPointDistance(latitude, longitude, radiusMeters);
      final int minLat = GeoEncodingUtils.encodeLatitude(box.minLat);
      final int maxLat = GeoEncodingUtils.encodeLatitude(box.maxLat);
      final int minLon;
      final int maxLon;
      final int minLon2;
      if (box.crossesDateline()) {
        minLon = Integer.MIN_VALUE;
        maxLon = GeoEncodingUtils.encodeLongitude(box.maxLon);
        minLon2 = GeoEncodingUtils.encodeLongitude(box.minLon);
      } else {
        minLon = GeoEncodingUtils.encodeLongitude(box.minLon);
        maxLon = GeoEncodingUtils.encodeLongitude(box.maxLon);
        minLon2 = Integer.MAX_VALUE;
      }
      final double sortKey = GeoUtils.distanceQuerySortKey(radiusMeters);
      final double axisLat = org.apache.lucene.geo.Rectangle.axisLat(latitude, radiusMeters);
      final GeoEncodingUtils.DistancePredicate distancePredicate =
          GeoEncodingUtils.createDistancePredicate(latitude, longitude, radiusMeters);
      return new CountableLatLonQuery(
          field,
          q,
          new Matcher() {
            @Override
            public PointValues.Relation relate(byte[] minPacked, byte[] maxPacked) {
              int cMinLat = NumericUtils.sortableBytesToInt(minPacked, 0);
              int cMaxLat = NumericUtils.sortableBytesToInt(maxPacked, 0);
              if (cMinLat > maxLat || cMaxLat < minLat) {
                return PointValues.Relation.CELL_OUTSIDE_QUERY;
              }
              int cMinLon = NumericUtils.sortableBytesToInt(minPacked, 4);
              int cMaxLon = NumericUtils.sortableBytesToInt(maxPacked, 4);
              if ((cMinLon > maxLon || cMaxLon < minLon) && cMaxLon < minLon2) {
                return PointValues.Relation.CELL_OUTSIDE_QUERY;
              }
              return GeoUtils.relate(
                  GeoEncodingUtils.decodeLatitude(cMinLat),
                  GeoEncodingUtils.decodeLatitude(cMaxLat),
                  GeoEncodingUtils.decodeLongitude(cMinLon),
                  GeoEncodingUtils.decodeLongitude(cMaxLon),
                  latitude,
                  longitude,
                  sortKey,
                  axisLat);
            }

            @Override
            public boolean matches(byte[] packed) {
              int lat = NumericUtils.sortableBytesToInt(packed, 0);
              if (lat > maxLat || lat < minLat) return false;
              int lon = NumericUtils.sortableBytesToInt(packed, 4);
              if ((lon > maxLon || lon < minLon) && lon < minLon2) return false;
              return distancePredicate.test(lat, lon);
            }
          });
    }

    static Query forPolygons(String field, Query q, Polygon[] polygons) {
      if (polygons == null || polygons.length == 0) return q;
      final Component2D component = LatLonGeometry.create(polygons);
      final int minLat = GeoEncodingUtils.encodeLatitude(component.getMinY());
      final int maxLat = GeoEncodingUtils.encodeLatitude(component.getMaxY());
      final int minLon = GeoEncodingUtils.encodeLongitude(component.getMinX());
      final int maxLon = GeoEncodingUtils.encodeLongitude(component.getMaxX());
      final GeoEncodingUtils.Component2DPredicate predicate =
          GeoEncodingUtils.createComponentPredicate(component);
      return new CountableLatLonQuery(
          field,
          q,
          new Matcher() {
            @Override
            public PointValues.Relation relate(byte[] minPacked, byte[] maxPacked) {
              int cMinLat = NumericUtils.sortableBytesToInt(minPacked, 0);
              int cMaxLat = NumericUtils.sortableBytesToInt(maxPacked, 0);
              if (cMinLat > maxLat || cMaxLat < minLat) {
                return PointValues.Relation.CELL_OUTSIDE_QUERY;
              }
              int cMinLon = NumericUtils.sortableBytesToInt(minPacked, 4);
              int cMaxLon = NumericUtils.sortableBytesToInt(maxPacked, 4);
              if (cMinLon > maxLon || cMaxLon < minLon) {
                return PointValues.Relation.CELL_OUTSIDE_QUERY;
              }
              return component.relate(
                  GeoEncodingUtils.decodeLongitude(cMinLon),
                  GeoEncodingUtils.decodeLongitude(cMaxLon),
                  GeoEncodingUtils.decodeLatitude(cMinLat),
                  GeoEncodingUtils.decodeLatitude(cMaxLat));
            }

            @Override
            public boolean matches(byte[] packed) {
              int lat = NumericUtils.sortableBytesToInt(packed, 0);
              if (lat > maxLat || lat < minLat) return false;
              int lon = NumericUtils.sortableBytesToInt(packed, 4);
              if (lon > maxLon || lon < minLon) return false;
              return predicate.test(lat, lon);
            }
          });
    }

    private int countPoints(LeafReaderContext ctx) throws IOException {
      if (ctx.reader().hasDeletions()) return -1;
      PointValues pv = ctx.reader().getPointValues(field);
      if (pv == null) return 0;
      if (pv.getNumDimensions() != 2 || pv.getBytesPerDimension() != Integer.BYTES) return -1;
      if (pv.size() != pv.getDocCount()) return -1;
      PointValues.Relation rootRel = matcher.relate(pv.getMinPackedValue(), pv.getMaxPackedValue());
      if (rootRel == PointValues.Relation.CELL_OUTSIDE_QUERY) return 0;
      if (rootRel == PointValues.Relation.CELL_INSIDE_QUERY) return pv.getDocCount();
      LeafCounter counter = new LeafCounter(matcher);
      countTree(pv.getPointTree(), matcher, counter);
      return Math.toIntExact(counter.count);
    }

    private static void countTree(
        PointValues.PointTree tree, Matcher matcher, LeafCounter counter) throws IOException {
      PointValues.Relation rel = matcher.relate(tree.getMinPackedValue(), tree.getMaxPackedValue());
      if (rel == PointValues.Relation.CELL_OUTSIDE_QUERY) return;
      if (rel == PointValues.Relation.CELL_INSIDE_QUERY) {
        counter.count += tree.size();
        return;
      }
      if (tree.moveToChild()) {
        do {
          countTree(tree, matcher, counter);
        } while (tree.moveToSibling());
        tree.moveToParent();
      } else {
        tree.visitDocValues(counter);
      }
    }

    private static final class LeafCounter implements PointValues.IntersectVisitor {
      private final Matcher matcher;
      long count;

      LeafCounter(Matcher matcher) {
        this.matcher = matcher;
      }

      @Override
      public void visit(int docID) {
        count++;
      }

      @Override
      public void visit(int docID, byte[] packedValue) {
        if (matcher.matches(packedValue)) {
          count++;
        }
      }

      @Override
      public void visit(DocIdSetIterator iterator, byte[] packedValue) throws IOException {
        if (matcher.matches(packedValue)) {
          while (iterator.nextDoc() != DocIdSetIterator.NO_MORE_DOCS) {
            count++;
          }
        }
      }

      @Override
      public PointValues.Relation compare(byte[] minPackedValue, byte[] maxPackedValue) {
        return matcher.relate(minPackedValue, maxPackedValue);
      }
    }

    @Override
    public Query rewrite(IndexSearcher indexSearcher) throws IOException {
      Query r = inner.rewrite(indexSearcher);
      if (r != inner) return r;
      return this;
    }

    @Override
    public Weight createWeight(IndexSearcher searcher, ScoreMode scoreMode, float boost)
        throws IOException {
      final Weight innerWeight = inner.createWeight(searcher, scoreMode, boost);
      return new ConstantScoreWeight(this, boost) {
        @Override
        public ScorerSupplier scorerSupplier(LeafReaderContext context) throws IOException {
          return innerWeight.scorerSupplier(context);
        }

        @Override
        public int count(LeafReaderContext context) throws IOException {
          int c = countPoints(context);
          return c >= 0 ? c : innerWeight.count(context);
        }

        @Override
        public boolean isCacheable(LeafReaderContext ctx) {
          return innerWeight.isCacheable(ctx);
        }

        @Override
        public Explanation explain(LeafReaderContext context, int doc) throws IOException {
          return innerWeight.explain(context, doc);
        }
      };
    }

    @Override
    public void visit(QueryVisitor visitor) {
      inner.visit(visitor);
    }

    @Override
    public String toString(String field) {
      return inner.toString(field);
    }

    @Override
    public boolean equals(Object o) {
      return sameClassAs(o) && inner.equals(((CountableLatLonQuery) o).inner);
    }

    @Override
    public int hashCode() {
      return 31 * classHash() + inner.hashCode();
    }
  }
}

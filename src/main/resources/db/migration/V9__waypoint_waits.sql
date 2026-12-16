-- Time spent at a route waypoint before sailing on: a port call, an anchorage, waiting for a pilot or a berth.
ALTER TABLE route_waypoint ADD COLUMN wait_h DOUBLE PRECISION NOT NULL DEFAULT 0 CHECK (wait_h >= 0 AND wait_h <= 720);

-- The airways layer of the chart asks for the segments inside the view.
CREATE INDEX airway_segment_from_position ON airway_segment (from_lat, from_lon);

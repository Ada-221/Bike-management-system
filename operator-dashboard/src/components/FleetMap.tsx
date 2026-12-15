import { useEffect, useRef, useState } from "react";
import L from "leaflet";
import "leaflet/dist/leaflet.css";
import type { Vehicle, Zone } from "../contracts/fleet";
import type { Location } from "../api/week4";

const colors = {
  AVAILABLE: "#26775b",
  RENTED: "#3767a6",
  MAINTENANCE_REQUIRED: "#b75225",
};
export function FleetMap({
  vehicles,
  locations,
  zones,
  demo,
  onSelect,
}: {
  vehicles: Vehicle[];
  locations: Location[];
  zones: Zone[];
  demo: boolean;
  onSelect: (id: string) => void;
}) {
  const element = useRef<HTMLDivElement>(null);
  const map = useRef<L.Map | null>(null);
  const layer = useRef<L.LayerGroup | null>(null);
  const zoneLayer = useRef<L.LayerGroup | null>(null);
  const markers = useRef(
    new Map<string, { marker: L.CircleMarker; signature: string }>(),
  );
  const fitted = useRef(false);
  const bounds = useRef<L.LatLngBounds | null>(null);
  const tiles = useRef<L.TileLayer | null>(null);
  const [tileError, setTileError] = useState(false);
  const popupContent = useRef<(id: string) => HTMLElement>(() =>
    document.createElement("div"),
  );
  useEffect(() => {
    // Avoid a pending zoom-transition callback running after navigation removes
    // the map. This also keeps fit-to-fleet predictable during live updates.
    const instance = L.map(element.current!, { zoomAnimation: false }).setView(
      [48.2082, 16.3738],
      12,
    );
    tiles.current = L.tileLayer(
      "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
      {
        maxZoom: 19,
        attribution:
          '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
      },
    ).addTo(instance);
    tiles.current.on("tileerror", () => setTileError(true));
    map.current = instance;
    layer.current = L.layerGroup().addTo(instance);
    zoneLayer.current = L.layerGroup().addTo(instance);
    const observer = new ResizeObserver(() => instance.invalidateSize());
    observer.observe(element.current!);
    return () => {
      observer.disconnect();
      tiles.current?.off("tileerror");
      instance.remove();
      map.current = null;
      fitted.current = false;
      markers.current.clear();
    };
  }, []);
  useEffect(() => {
    const group = zoneLayer.current;
    if (!group) return;
    group.clearLayers();
    for (const zone of zones) {
      const circle = L.circle([zone.centerLatitude, zone.centerLongitude], {
        radius: zone.radiusMeters,
        color: "#667f76",
        weight: 1,
        fillOpacity: 0.06,
      }).addTo(group);
      const label = document.createElement("span");
      label.textContent = zone.name;
      circle.bindTooltip(label);
    }
  }, [zones]);
  useEffect(() => {
    const group = layer.current;
    if (!group || !map.current) return;
    const points: L.LatLngTuple[] = [];
    const visible = new Set<string>();
    const positions = new Map(locations.map((p) => [p.vehicleId, p]));
    const positionOf = (v: Vehicle): L.LatLngTuple | null => {
      const location = positions.get(v.id);
      return location
        ? [location.latitude, location.longitude]
        : demo
          ? [v.latitude, v.longitude]
          : null;
    };
    popupContent.current = (id) => {
      const popup = document.createElement("div");
      const vehicle = vehicles.find((v) => v.id === id);
      if (!vehicle || !map.current) return popup;
      const center = positionOf(vehicle);
      if (!center) return popup;
      const heading = document.createElement("strong");
      heading.textContent = `${vehicle.label} · ${vehicle.batteryPercent}% · ${vehicle.status.replaceAll("_", " ")}`;
      popup.append(heading);
      const location = positions.get(id);
      if (location) {
        const time = document.createElement("p");
        time.textContent = `Position measured ${new Date(location.measuredAt).toLocaleString()} (${location.source})`;
        popup.append(time);
      }
      const point = map.current.latLngToContainerPoint(center);
      const nearby = vehicles.filter((v) => {
        const p = positionOf(v);
        return (
          p && map.current!.latLngToContainerPoint(p).distanceTo(point) <= 18
        );
      });
      if (nearby.length > 1) {
        const note = document.createElement("p");
        note.textContent = `${nearby.length} vehicles overlap at this zoom. Select a vehicle:`;
        popup.append(note);
      }
      for (const candidate of nearby) {
        const button = document.createElement("button");
        button.type = "button";
        button.textContent = `Inspect ${candidate.label}`;
        button.onclick = () => onSelect(candidate.id);
        popup.append(button, document.createElement("br"));
      }
      return popup;
    };
    for (const vehicle of vehicles) {
      const position = positions.get(vehicle.id);
      if (!position && !demo) continue;
      visible.add(vehicle.id);
      const point: L.LatLngTuple = [
        position?.latitude ?? vehicle.latitude,
        position?.longitude ?? vehicle.longitude,
      ];
      points.push(point);
      const label = `${vehicle.label} · ${vehicle.batteryPercent}% · ${vehicle.status.replaceAll("_", " ")}`;
      const signature = JSON.stringify([
        label,
        point,
        position?.measuredAt,
        position?.source,
      ]);
      const existing = markers.current.get(vehicle.id);
      if (existing?.signature === signature) continue;
      const marker =
        existing?.marker ??
        L.circleMarker(point, {
          radius: 9,
          color: "#fff",
          weight: 2,
          fillColor: colors[vehicle.status],
          fillOpacity: 1,
          className: "vehicle-marker",
        }).addTo(group);
      marker.setLatLng(point).setStyle({ fillColor: colors[vehicle.status] });
      const tooltip = document.createElement("span");
      tooltip.textContent = label;
      if (existing) {
        marker.setTooltipContent(tooltip.cloneNode(true) as HTMLElement);
        marker.bindPopup(() => popupContent.current(vehicle.id));
      } else {
        marker
          .bindTooltip(tooltip.cloneNode(true) as HTMLElement)
          .bindPopup(() => popupContent.current(vehicle.id));
      }
      const node = marker.getElement();
      node?.setAttribute("tabindex", "0");
      node?.setAttribute("role", "button");
      node?.setAttribute("aria-label", label);
      if (!existing) {
        node?.addEventListener("keydown", (e) => {
          if (
            (e as KeyboardEvent).key === "Enter" ||
            (e as KeyboardEvent).key === " "
          ) {
            e.preventDefault();
            marker.openPopup();
          }
        });
      }
      markers.current.set(vehicle.id, { marker, signature });
    }
    for (const [id, entry] of markers.current)
      if (!visible.has(id)) {
        group.removeLayer(entry.marker);
        markers.current.delete(id);
      }
    bounds.current = points.length ? L.latLngBounds(points) : null;
    if (!fitted.current && bounds.current) {
      map.current.fitBounds(bounds.current, { padding: [35, 35], maxZoom: 15 });
      fitted.current = true;
    }
  }, [vehicles, locations, demo, onSelect]);
  const positioned = demo
    ? vehicles.length
    : vehicles.filter((v) => locations.some((p) => p.vehicleId === v.id))
        .length;
  return (
    <section className="panel map-panel" aria-labelledby="map-title">
      <div className="panel-heading">
        <div>
          <p className="eyebrow">Live geography</p>
          <h2 id="map-title">Fleet map</h2>
        </div>
        <button
          className="action-button secondary-button"
          disabled={
            vehicles.length === 0 ||
            (!demo &&
              !locations.some((p) =>
                vehicles.some((v) => v.id === p.vehicleId),
              ))
          }
          onClick={() => {
            if (bounds.current)
              map.current?.fitBounds(bounds.current, {
                padding: [35, 35],
                maxZoom: 15,
              });
          }}
        >
          Fit vehicles
        </button>
      </div>
      <div
        ref={element}
        className="fleet-map"
        role="region"
        aria-label="Interactive fleet map"
      />
      {tileError && (
        <div className="map-tile-notice" role="note">
          <p>
            Some background map tiles could not load. Vehicle positions and the
            table remain available.
          </p>
          <button
            className="action-button secondary-button"
            onClick={() => {
              setTileError(false);
              tiles.current?.redraw();
            }}
          >
            Retry background map
          </button>
        </div>
      )}
      <p className="map-footer">
        {positioned} of {vehicles.length} loaded matching vehicles positioned.
        Available: green · On a ride: blue · Maintenance: orange. Select a
        marker or use the vehicle table.
      </p>
      <p className="fine-print">
        {demo
          ? "Fixed demo positions."
          : "Positions come from the location service; vehicles awaiting a position are omitted."}{" "}
        Background tiles require internet. Vehicle updates preserve your zoom
        and position.
      </p>
    </section>
  );
}

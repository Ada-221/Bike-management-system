import { useEffect, useRef } from "react";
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
  useEffect(() => {
    const instance = L.map(element.current!).setView([48.2082, 16.3738], 12);
    L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
      maxZoom: 19,
      attribution:
        '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
    }).addTo(instance);
    map.current = instance;
    layer.current = L.layerGroup().addTo(instance);
    zoneLayer.current = L.layerGroup().addTo(instance);
    const observer = new ResizeObserver(() => instance.invalidateSize());
    observer.observe(element.current!);
    return () => {
      observer.disconnect();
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
      const button = document.createElement("button");
      button.type = "button";
      button.textContent = `Inspect ${vehicle.label}`;
      button.onclick = () => onSelect(vehicle.id);
      const popup = document.createElement("div");
      popup.append(tooltip, document.createElement("br"), button);
      if (position) {
        const measured = document.createElement("p");
        measured.textContent = `Position measured ${new Date(position.measuredAt).toLocaleString()} (${position.source})`;
        popup.append(measured);
      }
      if (existing) {
        marker.setTooltipContent(tooltip.cloneNode(true) as HTMLElement);
        marker.setPopupContent(popup);
      } else {
        marker
          .bindTooltip(tooltip.cloneNode(true) as HTMLElement)
          .bindPopup(popup);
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

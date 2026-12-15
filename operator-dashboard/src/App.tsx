import { useMemo, useState } from "react";
import { FleetSnapshot } from "./components/FleetSnapshot";
import { ResourceNotice } from "./components/ResourceNotice";
import { fleetApi } from "./api/fleet";
import { demoFleet, sampleZones } from "./data/sampleFleet";
import { useFleetResource } from "./hooks/useFleetResource";
import { FleetFilters } from "./components/FleetFilters";
import { VehicleDetails } from "./components/VehicleDetails";
import type { VehicleFilters } from "./contracts/fleet";

import { FleetMap } from "./components/FleetMap";
import { ProposalReview } from "./components/ProposalReview";
import { useLiveUpdates } from "./hooks/useLiveUpdates";
import { getLocations, getZones, type Location } from "./api/week4";
import { usePlanner } from "./hooks/usePlanner";
const noLocations = async () => [] as Location[];
const demoZones = async () => sampleZones;
const sections = ["Overview", "Fleet", "Proposals"] as const;
type Section = (typeof sections)[number];

export default function App() {
  const [section, setSection] = useState<Section>("Overview");
  const [mode, setMode] = useState<"api" | "demo">("api");
  const [filters, setFilters] = useState<VehicleFilters>({});
  const [selectedVehicle, setSelectedVehicle] = useState<string | null>(null);
  const [operator, setOperator] = useState("");
  const planner = usePlanner(mode === "api");
  const source = mode === "api" ? fleetApi : demoFleet;
  const loadVehicles = useMemo(
    () => (signal?: AbortSignal) => source.listVehicles(signal, filters),
    [source, filters.status, filters.maxBattery],
  );
  const fleetLive = useLiveUpdates(mode === "api", "/fleet/stream", [
    "vehicle.updated",
    "fleet.status",
  ]);
  const locationLive = useLiveUpdates(mode === "api", "/locations/stream", [
    "location.updated",
  ]);
  const vehicles = useFleetResource(loadVehicles, fleetLive.revision);
  const summary = useFleetResource(source.getStatus, fleetLive.revision);
  const locations = useFleetResource(
    mode === "api" ? getLocations : noLocations,
    locationLive.revision,
  );
  const zones = useFleetResource(
    mode === "api" ? getZones : demoZones,
    fleetLive.revision,
  );
  const busy = vehicles.loading || summary.loading;
  const demo = mode === "demo";
  const metrics = [
    ["Total vehicles", summary.data?.totalVehicles, "Reported fleet total"],
    [
      "Available",
      summary.data?.countByStatus.AVAILABLE,
      "Vehicles marked available",
    ],
    [
      "Active rentals",
      summary.data?.activeRentals,
      "Includes trips with a fault",
    ],
    [
      "Needs attention",
      summary.data?.countByStatus.MAINTENANCE_REQUIRED,
      "Maintenance required",
    ],
  ] as const;
  const fleetList = (
    <>
      <FleetFilters key={mode} applied={filters} onApply={setFilters} />
      <p className="filter-summary">
        {filters.status
          ? `Status: ${filters.status === "MAINTENANCE_REQUIRED" ? "Needs maintenance" : filters.status === "RENTED" ? "On a ride" : "Available"}`
          : "All statuses"}{" "}
        ·{" "}
        {filters.maxBattery === undefined
          ? "Any battery level"
          : `Battery at or below ${filters.maxBattery}%`}
        . Fleet indicators always show the full fleet.
      </p>
      <ResourceNotice
        name="vehicles"
        loading={vehicles.loading}
        error={vehicles.error}
        hasData={vehicles.data !== null}
        retry={vehicles.refresh}
      />
      {vehicles.data !== null && (
        <FleetSnapshot
          vehicles={vehicles.data}
          zones={summary.data?.zones ?? []}
          total={summary.data?.totalVehicles}
          demo={demo}
          filtered={
            filters.status !== undefined || filters.maxBattery !== undefined
          }
          onSelect={setSelectedVehicle}
        />
      )}
      {vehicles.updatedAt && (
        <p className="snapshot-time">
          Vehicles fetched{" "}
          <time dateTime={vehicles.updatedAt}>
            {new Date(vehicles.updatedAt).toLocaleString()}
          </time>
          . {demo ? "Demo data." : "Automatically refreshed by fleet events."}
        </p>
      )}
    </>
  );

  return (
    <div className="app-shell">
      <a className="skip-link" href="#main-content">
        Skip to main content
      </a>
      <aside className="sidebar">
        <div className="brand">
          <span className="brand-mark" aria-hidden="true">
            ↗
          </span>
          <div>
            CEBP<span>Fleet operations</span>
          </div>
        </div>
        <p className="nav-caption">Workspace</p>
        <nav aria-label="Main navigation">
          {sections.map((name, index) => (
            <button
              key={name}
              aria-current={section === name ? "page" : undefined}
              onClick={() => setSection(name)}
            >
              <span aria-hidden="true">{["◫", "◎", "▤"][index]}</span>
              {name}
              {name === section && (
                <span className="nav-indicator" aria-hidden="true" />
              )}
            </button>
          ))}
        </nav>
        <div className="sidebar-footer">
          <span className="sidebar-label">Academic demonstrator</span>
          <p>
            E-bikes & scooters.
            <br />
            One shared view.
          </p>
          <span className="version">Week 05 / Reliable operations</span>
        </div>
      </aside>
      <div className="workspace">
        <header className="topbar">
          <span>
            Operations <span className="breadcrumb-separator">/</span>{" "}
            <strong>{section}</strong>
          </span>
          <span className="preview-badge">
            <i />
            {demo ? "Demo data" : "Backend data"}
          </span>
        </header>
        <main id="main-content" tabIndex={-1}>
          <div className="page-heading">
            <div>
              <p className="eyebrow">Operator dashboard</p>
              <h1>
                {section === "Overview"
                  ? "Keep the fleet moving."
                  : section === "Fleet"
                    ? "Every vehicle, in view."
                    : "A human makes the call."}
              </h1>
              <p>
                {section === "Overview"
                  ? "A shared picture of vehicles, service areas, and what needs attention."
                  : section === "Fleet"
                    ? "The foundation for vehicle monitoring and maintenance visibility."
                    : "A space to inspect suggestions and record operator decisions."}
              </p>
            </div>
            <span className="milestone-tag">Week 5</span>
          </div>
          <div className="preview-notice" role="note">
            <strong>{demo ? "Demo mode" : "Live fleet"}</strong>
            <span>
              {demo
                ? "Fixed synthetic vehicles for demonstration. This view does not read backend data."
                : "Fleet and location events refresh this view automatically. Connection status is shown below."}
            </span>
          </div>
          <div className="data-toolbar">
            <label htmlFor="data-source">Data source</label>
            <select
              id="data-source"
              value={mode}
              onChange={(event) => {
                setMode(event.target.value as "api" | "demo");
                setFilters({});
                setSelectedVehicle(null);
              }}
            >
              <option value="api">Backend</option>
              <option value="demo">Demo</option>
            </select>
            <button
              className="action-button"
              disabled={busy}
              onClick={() => {
                vehicles.refresh();
                summary.refresh();
                locations.refresh();
                zones.refresh();
              }}
            >
              {busy ? "Loading…" : "Refresh"}
            </button>
          </div>
          <p className="stream-status" role="status">
            Fleet: {fleetLive.status} · Locations: {locationLive.status}
          </p>
          {!demo &&
            (fleetLive.status !== "Live" || locationLive.status !== "Live") && (
              <button
                className="action-button secondary-button"
                onClick={() => {
                  fleetLive.reconnect();
                  locationLive.reconnect();
                }}
              >
                Reconnect live updates
              </button>
            )}
          <ResourceNotice
            name="fleet summary"
            loading={summary.loading}
            error={summary.error}
            hasData={summary.data !== null}
            retry={summary.refresh}
          />
          {section === "Overview" && (
            <>
              <section
                className="metrics"
                aria-label="Fleet indicators"
                aria-busy={summary.loading}
              >
                {metrics.map(([label, value, description], index) => (
                  <article className={`metric metric-${index}`} key={label}>
                    <p>{label}</p>
                    <strong>
                      {value === undefined ? "—" : value.toLocaleString()}
                    </strong>
                    <span>{description}</span>
                  </article>
                ))}
              </section>
              <div className="overview-grid">
                <FleetMap
                  vehicles={vehicles.data ?? []}
                  locations={locations.data ?? []}
                  zones={zones.data ?? []}
                  demo={demo}
                  onSelect={setSelectedVehicle}
                />
                <section className="panel proposal-panel">
                  <p className="eyebrow">Human-led decisions</p>
                  <h2>Review before action</h2>
                  <p>
                    Review charging and redistribution proposals, supporting
                    evidence, warnings, and the decision audit.
                  </p>
                  <button
                    className="action-button"
                    onClick={() => setSection("Proposals")}
                  >
                    Review proposals
                  </button>
                  <p className="fine-print">
                    Approval records a decision. It does not execute fleet
                    actions.
                  </p>
                </section>
              </div>
              <ResourceNotice
                name="vehicle locations"
                loading={locations.loading}
                error={locations.error}
                hasData={locations.data !== null}
                retry={locations.refresh}
              />
              <ResourceNotice
                name="map zones"
                loading={zones.loading}
                error={zones.error}
                hasData={zones.data !== null}
                retry={zones.refresh}
              />
              {fleetList}
            </>
          )}
          {section === "Fleet" && (
            <>
              {fleetList}
              <FleetMap
                vehicles={vehicles.data ?? []}
                locations={locations.data ?? []}
                zones={zones.data ?? []}
                demo={demo}
                onSelect={setSelectedVehicle}
              />
              <ResourceNotice
                name="vehicle locations"
                loading={locations.loading}
                error={locations.error}
                hasData={locations.data !== null}
                retry={locations.refresh}
              />
              <ResourceNotice
                name="map zones"
                loading={zones.loading}
                error={zones.error}
                hasData={zones.data !== null}
                retry={zones.refresh}
              />
            </>
          )}
          {section === "Proposals" && (
            <ProposalReview
              key={mode}
              demo={demo}
              operator={operator}
              onOperatorChange={setOperator}
              planner={planner}
            />
          )}
          <footer className="page-footer">
            <span>CEBP / E-bike & scooter fleet management</span>
            <span>Person 3 · Frontend / Week 5</span>
          </footer>
        </main>
        {selectedVehicle && (
          <VehicleDetails
            key={`${mode}:${selectedVehicle}`}
            revision={fleetLive.revision}
            vehicleId={selectedVehicle}
            source={source}
            zones={summary.data?.zones ?? []}
            demo={demo}
            onClose={() => setSelectedVehicle(null)}
          />
        )}
      </div>
    </div>
  );
}

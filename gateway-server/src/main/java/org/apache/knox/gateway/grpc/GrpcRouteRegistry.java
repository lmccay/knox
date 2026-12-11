/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.knox.gateway.grpc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gateway-wide table of gRPC service names and the topologies that serve them. Filled from each
 * topology's deployed route table when the topology is activated and cleared when it is
 * deactivated. Several topologies may serve the same gRPC service name; {@link #resolve} decides
 * which one a request goes to.
 */
public class GrpcRouteRegistry {

  /** A gRPC service name served by one topology. */
  public static final class Route {
    private final String topology;
    private final String prefix;

    Route(String topology, String prefix) {
      this.topology = topology;
      this.prefix = prefix;
    }

    public String getTopology() {
      return topology;
    }

    /** @return the Knox route prefix of the serving service, e.g. {@code /grpctest} */
    public String getPrefix() {
      return prefix;
    }
  }

  /** Outcome of resolving a gRPC service name for a request. */
  public static final class Resolution {
    public enum Outcome { FOUND, NOT_FOUND, AMBIGUOUS }

    private final Outcome outcome;
    private final Route route;
    private final List<String> candidates;

    private Resolution(Outcome outcome, Route route, List<String> candidates) {
      this.outcome = outcome;
      this.route = route;
      this.candidates = candidates;
    }

    static Resolution notFound() {
      return new Resolution(Outcome.NOT_FOUND, null, Collections.emptyList());
    }

    public Outcome getOutcome() {
      return outcome;
    }

    public Route getRoute() {
      return route;
    }

    /** @return the candidate topologies when the outcome is {@link Outcome#AMBIGUOUS} */
    public List<String> getCandidates() {
      return candidates;
    }
  }

  /* gRPC service name -> (topology name -> route) */
  private final Map<String, Map<String, Route>> routes = new ConcurrentHashMap<>();

  /* Dedicated port -> topology, for topologies mapped to a port other than the gateway port. */
  private final Map<Integer, String> mappedPortToTopology;

  /**
   * @param topologyPortMappings topology name to dedicated port, for topologies whose contexts are
   *                             bound to their own connector (exclude any mapped to the gateway port)
   */
  public GrpcRouteRegistry(Map<String, Integer> topologyPortMappings) {
    final Map<Integer, String> byPort = new HashMap<>();
    topologyPortMappings.forEach((topology, port) -> byPort.put(port, topology.toLowerCase(Locale.ROOT)));
    this.mappedPortToTopology = Collections.unmodifiableMap(byPort);
  }

  /**
   * Registers the routes of a topology, replacing any it registered before.
   *
   * @param topology the topology name
   * @param serviceNameToPrefix gRPC service name to Knox route prefix
   */
  public synchronized void register(String topology, Map<String, String> serviceNameToPrefix) {
    unregister(topology);
    serviceNameToPrefix.forEach((name, prefix) ->
        routes.computeIfAbsent(name, k -> new ConcurrentHashMap<>()).put(topology, new Route(topology, prefix)));
  }

  /**
   * Removes all routes of a topology.
   *
   * @param topology the topology name
   * @return true if the topology had any routes
   */
  public synchronized boolean unregister(String topology) {
    boolean removed = false;
    for (Map.Entry<String, Map<String, Route>> entry : routes.entrySet()) {
      removed |= entry.getValue().remove(topology) != null;
      if (entry.getValue().isEmpty()) {
        routes.remove(entry.getKey());
      }
    }
    return removed;
  }

  /**
   * Resolves the topology for a gRPC request.
   * <ul>
   *   <li>On a port-mapped topology's port, only that topology is considered.</li>
   *   <li>On any other port, port-mapped topologies are unreachable (their contexts are bound
   *       to their own connector) and are ignored.</li>
   *   <li>Exactly one remaining candidate is a match; more than one is ambiguous.</li>
   * </ul>
   *
   * @param serviceName the fully qualified gRPC service name
   * @param requestPort the local port the request arrived on
   * @return the resolution
   */
  public Resolution resolve(String serviceName, int requestPort) {
    final Map<String, Route> byTopology = routes.get(serviceName);
    if (byTopology == null || byTopology.isEmpty()) {
      return Resolution.notFound();
    }

    final String portTopology = mappedPortToTopology.get(requestPort);
    if (portTopology != null) {
      for (Route route : byTopology.values()) {
        if (route.getTopology().toLowerCase(Locale.ROOT).equals(portTopology)) {
          return new Resolution(Resolution.Outcome.FOUND, route, Collections.emptyList());
        }
      }
      return Resolution.notFound();
    }

    final List<Route> candidates = new ArrayList<>();
    for (Route route : byTopology.values()) {
      if (!mappedPortToTopology.containsValue(route.getTopology().toLowerCase(Locale.ROOT))) {
        candidates.add(route);
      }
    }
    if (candidates.isEmpty()) {
      return Resolution.notFound();
    }
    if (candidates.size() > 1) {
      final List<String> names = new ArrayList<>();
      candidates.forEach(route -> names.add(route.getTopology()));
      Collections.sort(names);
      return new Resolution(Resolution.Outcome.AMBIGUOUS, null, names);
    }
    return new Resolution(Resolution.Outcome.FOUND, candidates.get(0), Collections.emptyList());
  }
}

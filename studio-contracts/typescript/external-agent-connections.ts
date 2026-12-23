/** Registration only. None of these statuses attest remote execution or authentication. */
export interface ExternalAgentConnectionConfiguration {
  name: string;
  url: string;
  goal: string;
  observationMode: 'basic' | 'enhanced';
  credentialAlias: string;
  timeoutSeconds: number;
}
export interface ExternalAgentConnectionRecord {
  id: string;
  revision: number;
  versionId: string;
  configuration: ExternalAgentConnectionConfiguration;
  configurationStatus: 'draft';
  configurationValidation: 'valid';
  connectionStatus: 'not_tested';
  authenticationStatus: 'not_tested';
  capabilitiesStatus: 'not_tested';
  executionEnabled: false;
  contentSha256: string;
  createdAt: string;
  updatedAt: string;
}
export interface ExternalAgentConnectionValidation {
  valid: true;
  configuration: ExternalAgentConnectionConfiguration;
  networkTested: false;
}

export interface ExternalAgentConnectionPage {
  items: ExternalAgentConnectionRecord[];
  page: number;
  pageSize: number;
  total: number;
}

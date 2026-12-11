import { useQuery } from '@tanstack/react-query';
import { apiClient } from '../api/client';

export interface GitHubConnection {
  connected: boolean;
  canConnect: boolean;
  shared: boolean;
}

/** The organisation's GitHub connection. Shared by the setup notice and the Repositories page. */
export function useGitHubConnection() {
  return useQuery({
    queryKey: ['org-github'],
    queryFn: async () => (await apiClient.get('/org/github')).data as GitHubConnection,
  });
}

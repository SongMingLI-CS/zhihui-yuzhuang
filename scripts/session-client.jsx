/** Component entry for the isolated session test only. No runtime storage or network adapters. */
import React from 'react';
import { createRoot } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { SessionGuard } from '../web/src/components/SessionGuard';
import { TopBar } from '../web/src/components/TopBar';
import { LiveEventFeed } from '../web/src/components/dashboard/LiveEventFeed';
import * as admin from '../web/src/lib/http';
import * as h5 from '../h5/src/lib/http';

window.fixture = { admin, h5 };
if (location.pathname === '/b/dashboard') {
  createRoot(document.querySelector('#root')).render(
    <QueryClientProvider client={new QueryClient()}>
      <SessionGuard>
        <TopBar onMenuOpen={() => {}} menuButtonRef={null} />
        <LiveEventFeed />
      </SessionGuard>
    </QueryClientProvider>,
  );
}

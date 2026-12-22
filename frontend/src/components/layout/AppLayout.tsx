import { Outlet } from "react-router-dom";
import { ConfigProvider } from "antd";
import enUS from "antd/locale/en_US";
import dayjs from "dayjs";
import Sidebar from "./Sidebar";
import Header from "./Header";

import styles from "./AppLayout.module.css";

// Keep calendar labels and month names English in both live and preview routes.
dayjs.locale("en");

/**
 * Authenticated application shell: a fixed sidebar plus a header and a
 * scrollable main region that renders the matched child route.
 */
function AppLayout() {
  return (
    <ConfigProvider locale={enUS}>
      <div className={styles.appLayout}>
        <Sidebar />
        <div className={styles.mainWrapper}>
          <Header />

          <main className={styles.mainContent}>
            <Outlet />
          </main>
        </div>
      </div>
    </ConfigProvider>
  );
}

export default AppLayout;

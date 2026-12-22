import { RouterProvider } from "react-router-dom";
import { router } from "./router";

/** Root component: wires the app's router provider to the render tree. */
function App() {
  return <RouterProvider router={router} />;
}

export default App;